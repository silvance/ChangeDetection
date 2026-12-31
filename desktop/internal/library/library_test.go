package library

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// AddScan must be atomic: from the outside the scan exists either in
// full or not at all. We can't easily crash mid-import in-process, but
// we can verify the *visible* state after a successful import is sane
// and that any leftover ".staging-*" dirs are ignored by listings.
func TestAddScanAtomicAndStagingIgnored(t *testing.T) {
	dir := t.TempDir()
	lib, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}

	cs, err := lib.CreateCase("Atomic", "")
	if err != nil {
		t.Fatalf("CreateCase: %v", err)
	}

	// Plant a fake leftover staging dir that looks plausible. Listing
	// must skip it; the startup sweep would also have removed it (but we
	// didn't reopen the library after planting).
	scansDir := filepath.Join(dir, "cases", cs.ID, "scans")
	if err := os.MkdirAll(filepath.Join(scansDir, ".staging-leftover"), 0o755); err != nil {
		t.Fatalf("mkdir staging: %v", err)
	}
	// Even with a manifest in it, it must stay invisible — the directory
	// name is what marks it as in-flight, not the contents.
	if err := os.WriteFile(filepath.Join(scansDir, ".staging-leftover", "manifest.json"),
		[]byte(`{"id":"x","label":"ghost"}`), 0o644); err != nil {
		t.Fatalf("write fake manifest: %v", err)
	}

	scans, err := lib.ListScans(cs.ID)
	if err != nil {
		t.Fatalf("ListScans: %v", err)
	}
	if len(scans) != 0 {
		t.Fatalf("staging dir leaked into ListScans: %+v", scans)
	}
	count, err := lib.countScansLocked(cs.ID)
	if err != nil {
		t.Fatalf("countScansLocked: %v", err)
	}
	if count != 0 {
		t.Fatalf("staging dir leaked into count: %d", count)
	}

	added, err := lib.AddScan(cs.ID, Scan{Label: "test"}, ScanInputFiles{
		BeforeJPG: []byte("jpegA"),
		AfterJPG:  []byte("jpegB"),
		ResultPNG: []byte("pngR"),
	})
	if err != nil {
		t.Fatalf("AddScan: %v", err)
	}

	// Final dir must hold all four files.
	finalDir := filepath.Join(scansDir, added.ID)
	for _, name := range []string{"before.jpg", "after.jpg", "result.png", "manifest.json"} {
		if _, err := os.Stat(filepath.Join(finalDir, name)); err != nil {
			t.Errorf("missing %s in final scan dir: %v", name, err)
		}
	}

	// And no staging dir from the successful import should remain.
	entries, _ := os.ReadDir(scansDir)
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".staging-") && e.Name() != ".staging-leftover" {
			t.Errorf("AddScan left behind a staging dir: %s", e.Name())
		}
	}

	// Reopening the library should sweep ".staging-leftover".
	if _, err := Open(dir); err != nil {
		t.Fatalf("reopen: %v", err)
	}
	if _, err := os.Stat(filepath.Join(scansDir, ".staging-leftover")); !os.IsNotExist(err) {
		t.Errorf("startup sweep did not remove .staging-leftover (err=%v)", err)
	}
}

// Re-importing a scan with the same ID must be rejected, not silently
// overwrite the existing scan (which would break the chain of custody).
func TestAddScanRejectsDuplicateID(t *testing.T) {
	dir := t.TempDir()
	lib, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	cs, err := lib.CreateCase("Dup", "")
	if err != nil {
		t.Fatalf("CreateCase: %v", err)
	}
	first, err := lib.AddScan(cs.ID, Scan{ID: "fixed-id", Label: "first"}, ScanInputFiles{
		BeforeJPG: []byte("a"),
		AfterJPG:  []byte("b"),
	})
	if err != nil {
		t.Fatalf("first AddScan: %v", err)
	}
	if first.ID != "fixed-id" {
		t.Fatalf("expected fixed-id, got %q", first.ID)
	}
	_, err = lib.AddScan(cs.ID, Scan{ID: "fixed-id", Label: "second"}, ScanInputFiles{
		BeforeJPG: []byte("c"),
		AfterJPG:  []byte("d"),
	})
	if err == nil {
		t.Fatal("expected duplicate-id AddScan to fail, got nil")
	}
}

func TestValidID(t *testing.T) {
	good := []string{
		"3f2b1c9e-8a51-4c57-9b1e-0d6f0a2f7e11", // what CreateCase generates
		"scan_001", "A", "v1.2",
	}
	bad := []string{
		"", ".", "..", "...", ".staging-x", ".hidden",
		"a/b", `a\b`, "../x", "a b", "a\x00b", "é",
		strings.Repeat("a", maxIDLen+1),
	}
	for _, id := range good {
		if !ValidID(id) {
			t.Errorf("ValidID(%q) = false, want true", id)
		}
	}
	for _, id := range bad {
		if ValidID(id) {
			t.Errorf("ValidID(%q) = true, want false", id)
		}
	}
}

// Case and scan IDs become directory names and reach the library straight
// from URL path parameters. A ".." there used to resolve to the data
// directory itself: DELETE /api/v1/cases/.. removed the whole library.
func TestTraversalIDsNeverReachTheFilesystem(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "data")
	canary := filepath.Join(root, "canary.txt")
	if err := os.WriteFile(canary, []byte("still here"), 0o644); err != nil {
		t.Fatal(err)
	}
	lib, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	cs, err := lib.CreateCase("Keep me", "")
	if err != nil {
		t.Fatalf("CreateCase: %v", err)
	}
	files := ScanInputFiles{BeforeJPG: []byte("b"), AfterJPG: []byte("a")}
	scan, err := lib.AddScan(cs.ID, Scan{}, files)
	if err != nil {
		t.Fatalf("AddScan: %v", err)
	}

	for _, id := range []string{"..", ".", "../..", "x/../..", ""} {
		if err := lib.DeleteCase(id); !errors.Is(err, ErrInvalidID) {
			t.Errorf("DeleteCase(%q) = %v, want ErrInvalidID", id, err)
		}
		if _, err := lib.GetCase(id); !errors.Is(err, ErrInvalidID) {
			t.Errorf("GetCase(%q) = %v, want ErrInvalidID", id, err)
		}
		if _, err := lib.ListScans(id); !errors.Is(err, ErrInvalidID) {
			t.Errorf("ListScans(%q) = %v, want ErrInvalidID", id, err)
		}
		if _, err := lib.Ledger(id); !errors.Is(err, ErrInvalidID) {
			t.Errorf("Ledger(%q) = %v, want ErrInvalidID", id, err)
		}
		if err := lib.DeleteScan(cs.ID, id); !errors.Is(err, ErrInvalidID) {
			t.Errorf("DeleteScan(case, %q) = %v, want ErrInvalidID", id, err)
		}
		if _, err := lib.GetScan(id, scan.ID); !errors.Is(err, ErrInvalidID) {
			t.Errorf("GetScan(%q, scan) = %v, want ErrInvalidID", id, err)
		}
		if _, err := lib.ScanFilePath(cs.ID, scan.ID, id); !errors.Is(err, ErrInvalidID) {
			t.Errorf("ScanFilePath(.., %q) = %v, want ErrInvalidID", id, err)
		}
	}

	// A producer-chosen scan ID comes out of an untrusted manifest.
	for _, id := range []string{"..", "../../escaped", ".staging-fake", "a/b"} {
		if _, err := lib.AddScan(cs.ID, Scan{ID: id}, files); !errors.Is(err, ErrInvalidID) {
			t.Errorf("AddScan(ID=%q) = %v, want ErrInvalidID", id, err)
		}
	}

	if _, err := os.Stat(canary); err != nil {
		t.Errorf("file outside the library was touched: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "config.json")); err != nil {
		t.Errorf("library config was removed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(root, "escaped")); err == nil {
		t.Errorf("a scan was written outside the case")
	}
	if got, err := lib.GetCase(cs.ID); err != nil || got.Name != "Keep me" {
		t.Errorf("existing case damaged: %+v, %v", got, err)
	}
}

// Missing things are ErrNotFound, not a raw *PathError: the HTTP layer
// turns the former into a 404 and must never relay the latter, which
// spells out the absolute data-directory path.
func TestMissingCaseAndScanAreErrNotFound(t *testing.T) {
	dir := t.TempDir()
	lib, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	cs, err := lib.CreateCase("c", "")
	if err != nil {
		t.Fatalf("CreateCase: %v", err)
	}
	const missing = "00000000-0000-0000-0000-000000000000"

	_, err = lib.GetCase(missing)
	wantNotFound(t, "GetCase", err, dir)
	_, err = lib.ListScans(missing)
	wantNotFound(t, "ListScans", err, dir)
	_, err = lib.Ledger(missing)
	wantNotFound(t, "Ledger", err, dir)
	_, err = lib.GetScan(cs.ID, missing)
	wantNotFound(t, "GetScan", err, dir)
	_, err = lib.ScanFilePath(cs.ID, missing, "before.jpg")
	wantNotFound(t, "ScanFilePath", err, dir)
	_, err = lib.AddScan(missing, Scan{}, ScanInputFiles{BeforeJPG: []byte("b"), AfterJPG: []byte("a")})
	wantNotFound(t, "AddScan", err, dir)

	// An existing but empty case lists as empty, not as an error or nil.
	scans, err := lib.ListScans(cs.ID)
	if err != nil || scans == nil || len(scans) != 0 {
		t.Errorf("ListScans(empty case) = %#v, %v; want empty non-nil slice", scans, err)
	}
}

func wantNotFound(t *testing.T, what string, err error, dataDir string) {
	t.Helper()
	if !errors.Is(err, ErrNotFound) {
		t.Errorf("%s: err = %v, want ErrNotFound", what, err)
		return
	}
	if strings.Contains(err.Error(), dataDir) {
		t.Errorf("%s: error leaks the data dir: %v", what, err)
	}
}
