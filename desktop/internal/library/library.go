// Package library is PixelSentinel's on-disk evidence library.
//
// Layout under the data directory:
//
//	<data>/config.json          server config (pairing token, etc.)
//	<data>/cases/<case-id>/meta.json
//	<data>/cases/<case-id>/scans/<scan-id>/manifest.json
//	<data>/cases/<case-id>/scans/<scan-id>/{before,after,result}.{jpg,png}
//
// Single-process for now: a process-wide RWMutex serialises writes. There's
// no SQLite/BoltDB dependency on purpose — a flat-file layout keeps the
// binary self-contained and the data trivially auditable from the shell
// (which matters for an evidence tool).
package library

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
)

// ── Errors ─────────────────────────────────────────────────────────────────

// Sentinel errors, so the HTTP layer can pick a status code with errors.Is
// instead of echoing raw filesystem errors (and their absolute paths) to
// whoever is on the other end of the socket.
var (
	// ErrNotFound means the case or scan does not exist.
	ErrNotFound = errors.New("not found")
	// ErrInvalidID means a case or scan ID is not a plain identifier.
	ErrInvalidID = errors.New("invalid id")
	// ErrScanExists means a scan with the same ID is already in the case.
	ErrScanExists = errors.New("scan already exists")
)

// maxIDLen bounds case and scan IDs. Server-generated IDs are 36-char UUIDs;
// the headroom is for producer-chosen scan IDs.
const maxIDLen = 128

// ValidID reports whether id is safe to use as a single path element under
// the library root. Case and scan IDs become directory names, and scan IDs
// can arrive from an untrusted Evidence Pack manifest or straight from a URL
// path parameter, so anything that is not a plain identifier is refused:
// "..", path separators, and the dot-prefixed names the library reserves for
// its own staging and temp entries.
func ValidID(id string) bool {
	if id == "" || len(id) > maxIDLen || id[0] == '.' {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9':
		case c == '-', c == '_', c == '.':
		default:
			return false
		}
	}
	return true
}

func checkID(kind, id string) error {
	if !ValidID(id) {
		return fmt.Errorf("%s id: %w", kind, ErrInvalidID)
	}
	return nil
}

// notFound maps a missing-file error to ErrNotFound; other errors pass
// through unchanged.
func notFound(kind string, err error) error {
	if errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("%s %w", kind, ErrNotFound)
	}
	return err
}

// ── On-disk types ──────────────────────────────────────────────────────────

// Case groups related scans (typically one TSCM sweep).
type Case struct {
	ID        string    `json:"id"`
	Name      string    `json:"name"`
	Notes     string    `json:"notes,omitempty"`
	CreatedAt time.Time `json:"createdAt"`
	UpdatedAt time.Time `json:"updatedAt"`
}

// CaseSummary is a Case plus a derived scan count, returned by listings.
type CaseSummary struct {
	Case
	ScanCount int `json:"scanCount"`
}

// Scan is a single before/after/result triple inside a case, usually imported
// from the phone client as an Evidence Pack.
type Scan struct {
	ID     string `json:"id"`
	CaseID string `json:"caseId"`
	Label  string `json:"label"`
	// Target groups scans of the same physical place across visits, so the
	// time-series view can stack them. Empty string is treated as
	// "Untagged" by the UI. Operators set it on the desktop after import.
	Target     string     `json:"target,omitempty"`
	CapturedAt time.Time  `json:"capturedAt"`
	ImportedAt time.Time  `json:"importedAt"`
	Source     string     `json:"source"` // e.g. "phone:android"
	Stats      ScanStats  `json:"stats"`
	Params     ScanParams `json:"params"`
	Files      ScanFiles  `json:"files"`

	// ── Tamper-evident hash chain (filled by AddScan) ─────────────────────
	// ContentHash is the SHA-256 of the canonical content of this scan
	// (before|after|result bytes concatenated in order). PrevHash is the
	// ContentHash of the previous scan in the same case (newest-first
	// chronological lookup), or empty for the first scan in a case.
	ContentHash string `json:"contentHash"`
	PrevHash    string `json:"prevHash,omitempty"`

	// ── Producer signature (from the imported Evidence Pack manifest) ────
	// Signed is true when the pack carried a Signer + Signature pair.
	// Verified is true when Signed is true AND the signature checked out
	// against the embedded public key AND the manifest digests matched
	// the actual file bytes.
	Signed            bool   `json:"signed"`
	Verified          bool   `json:"verified"`
	SignerFingerprint string `json:"signerFingerprint,omitempty"`
	SignerPublicKey   string `json:"signerPublicKey,omitempty"`
}

// ScanStats mirrors the analysis numbers produced by the imgproc core.
type ScanStats struct {
	ChangedPct    float64 `json:"changedPct"`
	ChangedPixels int     `json:"changedPixels"`
	Regions       int     `json:"regions"`
}

// ScanParams are the analysis parameters that were used to produce Stats /
// the result image. Stored so the desktop can later re-run the same scan
// reproducibly.
type ScanParams struct {
	Strength       int     `json:"strength"`
	MorphSize      int     `json:"morphSize"`
	CloseSize      int     `json:"closeSize"`
	MinRegion      int     `json:"minRegion"`
	PreBlurSigma   float64 `json:"preBlurSigma"`
	NormalizeLuma  bool    `json:"normalizeLuma"`
	HighlightR     int     `json:"highlightR"`
	HighlightG     int     `json:"highlightG"`
	HighlightB     int     `json:"highlightB"`
	HighlightAlpha float64 `json:"highlightAlpha"`
}

// ScanFiles records the on-disk files for a scan. Names are relative to the
// scan's directory.
type ScanFiles struct {
	Before string  `json:"before"`
	After  string  `json:"after"`
	Result *string `json:"result,omitempty"`
}

// ── Server config ──────────────────────────────────────────────────────────

type config struct {
	PairingToken string `json:"pairingToken"`
}

// ── Library type ───────────────────────────────────────────────────────────

// Library is a process-wide handle to the on-disk store. Open() returns one;
// callers should keep the same Library for the life of the server.
type Library struct {
	dir   string
	mu    sync.RWMutex
	cfg   config
	trust *TrustStore
}

// Trust exposes the trusted-signer allow-list. Callers (typically the
// HTTP layer) use it to add / remove fingerprints and to ask "is this
// pack signed by a known phone?" when rendering scans.
func (l *Library) Trust() *TrustStore { return l.trust }

// Open initialises (or loads) a library rooted at dir.
func Open(dir string) (*Library, error) {
	if err := os.MkdirAll(filepath.Join(dir, "cases"), 0o755); err != nil {
		return nil, fmt.Errorf("create cases dir: %w", err)
	}
	l := &Library{dir: dir}
	if err := l.loadOrInitConfig(); err != nil {
		return nil, err
	}
	ts, err := openTrustStore(l.trustPath())
	if err != nil {
		return nil, err
	}
	l.trust = ts
	// Sweep any ".staging-*" directories left behind by a crashed previous
	// run. They're invisible to readers but eat disk; clean them up at
	// startup so they don't accumulate.
	l.sweepStaging()
	return l, nil
}

// sweepStaging walks every case's scans dir and removes ".staging-*"
// directories. Best-effort: errors are reported to stderr but do not
// block startup. Safe to call concurrently with nothing because
// AddScan holds the write lock while it owns a staging dir.
func (l *Library) sweepStaging() {
	entries, err := os.ReadDir(l.casesDir())
	if err != nil {
		return
	}
	for _, e := range entries {
		if !e.IsDir() || !ValidID(e.Name()) {
			continue
		}
		scansDir := l.caseScansDir(e.Name())
		scans, err := os.ReadDir(scansDir)
		if err != nil {
			continue
		}
		for _, s := range scans {
			if !s.IsDir() || !isStagingDir(s.Name()) {
				continue
			}
			path := filepath.Join(scansDir, s.Name())
			if err := os.RemoveAll(path); err != nil {
				fmt.Fprintf(os.Stderr, "pixelsentinel: sweep %s: %v\n", path, err)
			}
		}
	}
}

func (l *Library) loadOrInitConfig() error {
	path := filepath.Join(l.dir, "config.json")
	b, err := os.ReadFile(path)
	switch {
	case errors.Is(err, os.ErrNotExist):
		tok, err := generateToken()
		if err != nil {
			return err
		}
		l.cfg = config{PairingToken: tok}
		return l.saveConfig()
	case err != nil:
		return fmt.Errorf("read config: %w", err)
	}
	if err := json.Unmarshal(b, &l.cfg); err != nil {
		return fmt.Errorf("parse config: %w", err)
	}
	if l.cfg.PairingToken == "" {
		tok, err := generateToken()
		if err != nil {
			return err
		}
		l.cfg.PairingToken = tok
		return l.saveConfig()
	}
	return nil
}

func (l *Library) saveConfig() error {
	return writeJSONAtomic(filepath.Join(l.dir, "config.json"), l.cfg)
}

// PairingToken returns the static token a phone client must present to
// import an Evidence Pack. Treat it like a password.
func (l *Library) PairingToken() string {
	l.mu.RLock()
	defer l.mu.RUnlock()
	return l.cfg.PairingToken
}

// ── Cases ──────────────────────────────────────────────────────────────────

func (l *Library) casesDir() string { return filepath.Join(l.dir, "cases") }
func (l *Library) caseDir(id string) string {
	return filepath.Join(l.casesDir(), id)
}
func (l *Library) caseMetaPath(id string) string {
	return filepath.Join(l.caseDir(id), "meta.json")
}
func (l *Library) caseScansDir(id string) string {
	return filepath.Join(l.caseDir(id), "scans")
}

// CreateCase creates a new empty case with a freshly generated UUID.
func (l *Library) CreateCase(name, notes string) (*Case, error) {
	l.mu.Lock()
	defer l.mu.Unlock()

	now := time.Now().UTC()
	c := &Case{
		ID:        uuid.NewString(),
		Name:      name,
		Notes:     notes,
		CreatedAt: now,
		UpdatedAt: now,
	}
	if err := os.MkdirAll(l.caseScansDir(c.ID), 0o755); err != nil {
		return nil, err
	}
	if err := writeJSONAtomic(l.caseMetaPath(c.ID), c); err != nil {
		return nil, err
	}
	return c, nil
}

// ListCases returns all cases sorted newest-first by UpdatedAt.
func (l *Library) ListCases() ([]CaseSummary, error) {
	l.mu.RLock()
	defer l.mu.RUnlock()

	entries, err := os.ReadDir(l.casesDir())
	if err != nil {
		return nil, err
	}
	out := make([]CaseSummary, 0, len(entries))
	for _, e := range entries {
		if !e.IsDir() || !ValidID(e.Name()) {
			continue
		}
		c, err := l.readCaseLocked(e.Name())
		if err != nil {
			continue // skip corrupt entries
		}
		count, _ := l.countScansLocked(c.ID)
		out = append(out, CaseSummary{Case: *c, ScanCount: count})
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].UpdatedAt.After(out[j].UpdatedAt)
	})
	return out, nil
}

// GetCase returns the case with the given ID.
func (l *Library) GetCase(id string) (*Case, error) {
	if err := checkID("case", id); err != nil {
		return nil, err
	}
	l.mu.RLock()
	defer l.mu.RUnlock()
	return l.readCaseLocked(id)
}

func (l *Library) readCaseLocked(id string) (*Case, error) {
	b, err := os.ReadFile(l.caseMetaPath(id))
	if err != nil {
		return nil, notFound("case", err)
	}
	var c Case
	if err := json.Unmarshal(b, &c); err != nil {
		return nil, err
	}
	return &c, nil
}

// DeleteCase removes a case and all of its scans. There is no trash —
// callers should confirm with the user first.
func (l *Library) DeleteCase(id string) error {
	if err := checkID("case", id); err != nil {
		return err
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	return os.RemoveAll(l.caseDir(id))
}

func (l *Library) touchCaseLocked(id string) error {
	c, err := l.readCaseLocked(id)
	if err != nil {
		return err
	}
	c.UpdatedAt = time.Now().UTC()
	return writeJSONAtomic(l.caseMetaPath(id), c)
}

// ── Scans ──────────────────────────────────────────────────────────────────

func (l *Library) scanDir(caseID, scanID string) string {
	return filepath.Join(l.caseScansDir(caseID), scanID)
}
func (l *Library) scanManifestPath(caseID, scanID string) string {
	return filepath.Join(l.scanDir(caseID, scanID), "manifest.json")
}

// ScanFiles is the set of bytes a caller hands to AddScan when importing.
// The result is optional.
type ScanInputFiles struct {
	BeforeJPG []byte
	AfterJPG  []byte
	ResultPNG []byte // may be nil
}

// AddScan persists a new scan into the given case. Computes the
// content hash and chains it to the previous scan in the case so the
// resulting library is tamper-evident: changing any saved bytes or
// reordering scans within a case will break the chain.
//
// Imports are atomic: all four files (before, after, result, manifest)
// are written into a hidden staging directory next to the scans dir,
// and only renamed into place once every byte is on disk. A crash mid-
// import therefore leaves a "staging-*" directory (which listScans
// already ignores because it has no manifest.json) and never a half-
// written scan that the UI would treat as real.
func (l *Library) AddScan(caseID string, s Scan, files ScanInputFiles) (*Scan, error) {
	if err := checkID("case", caseID); err != nil {
		return nil, err
	}
	// The scan ID is optional (one is generated below), but when the producer
	// supplied one it becomes a directory name, so it gets the same scrutiny.
	if s.ID != "" {
		if err := checkID("scan", s.ID); err != nil {
			return nil, err
		}
	}
	if len(files.BeforeJPG) == 0 || len(files.AfterJPG) == 0 {
		return nil, errors.New("before and after images are required")
	}
	l.mu.Lock()
	defer l.mu.Unlock()

	if _, err := l.readCaseLocked(caseID); err != nil {
		return nil, err
	}

	if s.ID == "" {
		s.ID = uuid.NewString()
	}
	s.CaseID = caseID
	if s.ImportedAt.IsZero() {
		s.ImportedAt = time.Now().UTC()
	}
	if s.CapturedAt.IsZero() {
		s.CapturedAt = s.ImportedAt
	}
	if s.Source == "" {
		s.Source = "unknown"
	}

	// Compute the content hash before persisting anything: this is what
	// the chain commits to.
	s.ContentHash = computeContentHash(files.BeforeJPG, files.AfterJPG, files.ResultPNG)

	// Chain to the most recently *imported* prior scan in this case.
	// ImportedAt is set here on the server, so it's monotonic and
	// unambiguous (CapturedAt comes from the phone and can collide).
	if prev, err := l.scansByImportLocked(caseID); err == nil && len(prev) > 0 {
		s.PrevHash = prev[len(prev)-1].ContentHash
	}

	scansDir := l.caseScansDir(caseID)
	if err := os.MkdirAll(scansDir, 0o755); err != nil {
		return nil, err
	}
	finalDir := l.scanDir(caseID, s.ID)
	if _, err := os.Stat(finalDir); err == nil {
		return nil, fmt.Errorf("%w: %s", ErrScanExists, s.ID)
	}

	// MkdirTemp creates a uniquely-named sibling so two concurrent imports
	// (or a retry after a crash) can never collide. The leading "." plus
	// missing manifest.json makes listScans skip it.
	stagingDir, err := os.MkdirTemp(scansDir, ".staging-*")
	if err != nil {
		return nil, err
	}
	committed := false
	defer func() {
		if !committed {
			os.RemoveAll(stagingDir)
		}
	}()

	if err := os.WriteFile(filepath.Join(stagingDir, "before.jpg"), files.BeforeJPG, 0o644); err != nil {
		return nil, err
	}
	s.Files.Before = "before.jpg"

	if err := os.WriteFile(filepath.Join(stagingDir, "after.jpg"), files.AfterJPG, 0o644); err != nil {
		return nil, err
	}
	s.Files.After = "after.jpg"

	if len(files.ResultPNG) > 0 {
		if err := os.WriteFile(filepath.Join(stagingDir, "result.png"), files.ResultPNG, 0o644); err != nil {
			return nil, err
		}
		name := "result.png"
		s.Files.Result = &name
	}

	manifestBytes, err := json.MarshalIndent(s, "", "  ")
	if err != nil {
		return nil, err
	}
	if err := os.WriteFile(filepath.Join(stagingDir, "manifest.json"), manifestBytes, 0o644); err != nil {
		return nil, err
	}

	// os.Rename of a directory is atomic on the same filesystem — the
	// scan either exists in full or not at all from any reader's view.
	if err := os.Rename(stagingDir, finalDir); err != nil {
		return nil, err
	}
	committed = true

	if err := l.touchCaseLocked(caseID); err != nil {
		// Non-fatal: the scan is on disk, just couldn't bump the case mtime.
		fmt.Fprintf(os.Stderr, "pixelsentinel: touch case %s: %v\n", caseID, err)
	}
	return &s, nil
}

// computeContentHash is the canonical hash function for a scan's content.
// Order matters: before, after, then result (if present). Length-prefixing
// each section means concatenation can't be confused (i.e. a scan with
// before=AB,after=C and one with before=A,after=BC don't collide).
func computeContentHash(beforeJPG, afterJPG, resultPNG []byte) string {
	h := sha256.New()
	writeLengthPrefixed(h, beforeJPG)
	writeLengthPrefixed(h, afterJPG)
	if len(resultPNG) > 0 {
		writeLengthPrefixed(h, resultPNG)
	} else {
		// Marker for "no result" so a missing result is distinguishable
		// from a zero-byte one.
		writeLengthPrefixed(h, nil)
	}
	return hex.EncodeToString(h.Sum(nil))
}

func writeLengthPrefixed(w io.Writer, b []byte) {
	var hdr [8]byte
	n := uint64(len(b))
	for i := 0; i < 8; i++ {
		hdr[i] = byte(n >> (8 * (7 - i)))
	}
	w.Write(hdr[:])
	w.Write(b)
}

// ListScans returns all scans in a case sorted newest-first by CapturedAt.
func (l *Library) ListScans(caseID string) ([]Scan, error) {
	if err := checkID("case", caseID); err != nil {
		return nil, err
	}
	l.mu.RLock()
	defer l.mu.RUnlock()
	if _, err := l.readCaseLocked(caseID); err != nil {
		return nil, err
	}
	return l.listScansLocked(caseID)
}

// scansByImportLocked returns scans for a case sorted by ImportedAt
// ascending (oldest-first). Used for hash-chain construction and ledger
// rendering — both depend on a deterministic, server-controlled order
// that listScansLocked (sorted by CapturedAt for display) cannot give.
func (l *Library) scansByImportLocked(caseID string) ([]Scan, error) {
	scans, err := l.listScansLocked(caseID)
	if err != nil {
		return nil, err
	}
	out := make([]Scan, len(scans))
	copy(out, scans)
	sort.SliceStable(out, func(i, j int) bool {
		if !out[i].ImportedAt.Equal(out[j].ImportedAt) {
			return out[i].ImportedAt.Before(out[j].ImportedAt)
		}
		// Tie-break by ID so the order is deterministic across processes.
		return out[i].ID < out[j].ID
	})
	return out, nil
}

func (l *Library) listScansLocked(caseID string) ([]Scan, error) {
	entries, err := os.ReadDir(l.caseScansDir(caseID))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return []Scan{}, nil
		}
		return nil, err
	}
	out := make([]Scan, 0, len(entries))
	for _, e := range entries {
		if !e.IsDir() || !ValidID(e.Name()) {
			continue
		}
		s, err := l.readScanLocked(caseID, e.Name())
		if err != nil {
			continue
		}
		out = append(out, *s)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CapturedAt.After(out[j].CapturedAt)
	})
	return out, nil
}

func (l *Library) countScansLocked(caseID string) (int, error) {
	entries, err := os.ReadDir(l.caseScansDir(caseID))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return 0, nil
		}
		return 0, err
	}
	n := 0
	for _, e := range entries {
		if e.IsDir() && ValidID(e.Name()) {
			n++
		}
	}
	return n, nil
}

// isStagingDir matches the ".staging-*" pattern produced by AddScan.
// Such directories represent in-flight or orphaned (crashed) imports
// and must be invisible to readers — only AddScan's own rename promotes
// them into the case.
func isStagingDir(name string) bool {
	return len(name) > len(".staging-") && strings.HasPrefix(name, ".staging-")
}

// GetScan returns a scan by id.
func (l *Library) GetScan(caseID, scanID string) (*Scan, error) {
	if err := checkScanIDs(caseID, scanID); err != nil {
		return nil, err
	}
	l.mu.RLock()
	defer l.mu.RUnlock()
	return l.readScanLocked(caseID, scanID)
}

func (l *Library) readScanLocked(caseID, scanID string) (*Scan, error) {
	b, err := os.ReadFile(l.scanManifestPath(caseID, scanID))
	if err != nil {
		return nil, notFound("scan", err)
	}
	var s Scan
	if err := json.Unmarshal(b, &s); err != nil {
		return nil, err
	}
	return &s, nil
}

// ScanFilePath returns an absolute path to a file inside a scan, refusing
// any path that would escape the scan dir.
func (l *Library) ScanFilePath(caseID, scanID, name string) (string, error) {
	if err := checkScanIDs(caseID, scanID); err != nil {
		return "", err
	}
	// Same rule as IDs: one plain path element, nothing dot-prefixed.
	if !ValidID(name) {
		return "", fmt.Errorf("file name: %w", ErrInvalidID)
	}
	l.mu.RLock()
	defer l.mu.RUnlock()
	path := filepath.Join(l.scanDir(caseID, scanID), name)
	if fi, err := os.Stat(path); err != nil {
		return "", notFound("file", err)
	} else if !fi.Mode().IsRegular() {
		return "", fmt.Errorf("file %w", ErrNotFound)
	}
	return path, nil
}

func checkScanIDs(caseID, scanID string) error {
	if err := checkID("case", caseID); err != nil {
		return err
	}
	return checkID("scan", scanID)
}

// LedgerEntry is one row of the verifiable hash chain for a case.
type LedgerEntry struct {
	ScanID      string    `json:"scanId"`
	Label       string    `json:"label"`
	CapturedAt  time.Time `json:"capturedAt"`
	ContentHash string    `json:"contentHash"`
	PrevHash    string    `json:"prevHash,omitempty"`
	Verified    bool      `json:"verified"`
	VerifyError string    `json:"verifyError,omitempty"`
	ChainBroken bool      `json:"chainBroken,omitempty"`
}

// Ledger returns the full verifiable hash chain for a case in import order
// (oldest-first), recomputing each scan's contentHash from the bytes on
// disk and checking that the chain's prevHash links match.
func (l *Library) Ledger(caseID string) ([]LedgerEntry, error) {
	if err := checkID("case", caseID); err != nil {
		return nil, err
	}
	l.mu.RLock()
	defer l.mu.RUnlock()

	if _, err := l.readCaseLocked(caseID); err != nil {
		return nil, err
	}

	chrono, err := l.scansByImportLocked(caseID)
	if err != nil {
		return nil, err
	}

	out := make([]LedgerEntry, 0, len(chrono))
	expectedPrev := ""
	for _, s := range chrono {
		entry := LedgerEntry{
			ScanID:      s.ID,
			Label:       s.Label,
			CapturedAt:  s.CapturedAt,
			ContentHash: s.ContentHash,
			PrevHash:    s.PrevHash,
		}

		// Recompute the content hash from the actual files on disk.
		beforePath := filepath.Join(l.scanDir(caseID, s.ID), s.Files.Before)
		afterPath := filepath.Join(l.scanDir(caseID, s.ID), s.Files.After)
		var resultBytes []byte
		if s.Files.Result != nil && *s.Files.Result != "" {
			resultBytes, _ = os.ReadFile(filepath.Join(l.scanDir(caseID, s.ID), *s.Files.Result))
		}
		beforeBytes, errB := os.ReadFile(beforePath)
		afterBytes, errA := os.ReadFile(afterPath)
		switch {
		case errB != nil:
			entry.VerifyError = "before missing: " + errB.Error()
		case errA != nil:
			entry.VerifyError = "after missing: " + errA.Error()
		default:
			recomputed := computeContentHash(beforeBytes, afterBytes, resultBytes)
			entry.Verified = recomputed == s.ContentHash
			if !entry.Verified {
				entry.VerifyError = "content hash mismatch"
			}
		}

		if s.PrevHash != expectedPrev {
			entry.ChainBroken = true
		}
		expectedPrev = s.ContentHash

		out = append(out, entry)
	}
	return out, nil
}

// ScanMetaPatch is the set of editable scan fields. nil = leave unchanged.
type ScanMetaPatch struct {
	Label  *string
	Target *string
}

// UpdateScanMeta edits a scan's user-facing metadata (label / target).
// Content-bearing fields (files, params, hashes, timestamps) are
// immutable from this entry point — changing them would invalidate the
// chain of custody.
func (l *Library) UpdateScanMeta(caseID, scanID string, patch ScanMetaPatch) (*Scan, error) {
	if err := checkScanIDs(caseID, scanID); err != nil {
		return nil, err
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	s, err := l.readScanLocked(caseID, scanID)
	if err != nil {
		return nil, err
	}
	if patch.Label != nil {
		s.Label = *patch.Label
	}
	if patch.Target != nil {
		s.Target = *patch.Target
	}
	if err := writeJSONAtomic(l.scanManifestPath(caseID, scanID), s); err != nil {
		return nil, err
	}
	_ = l.touchCaseLocked(caseID)
	return s, nil
}

// DeleteScan removes a scan and its files.
func (l *Library) DeleteScan(caseID, scanID string) error {
	if err := checkScanIDs(caseID, scanID); err != nil {
		return err
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if err := os.RemoveAll(l.scanDir(caseID, scanID)); err != nil {
		return err
	}
	_ = l.touchCaseLocked(caseID)
	return nil
}

// ── Helpers ────────────────────────────────────────────────────────────────

func writeJSONAtomic(path string, v any) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".tmp-*.json")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	enc := json.NewEncoder(tmp)
	enc.SetIndent("", "  ")
	if err := enc.Encode(v); err != nil {
		tmp.Close()
		os.Remove(tmpPath)
		return err
	}
	if err := tmp.Close(); err != nil {
		os.Remove(tmpPath)
		return err
	}
	return os.Rename(tmpPath, path)
}

func generateToken() (string, error) {
	var b [24]byte
	if _, err := io.ReadFull(rand.Reader, b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}
