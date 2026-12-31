package v1

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"

	"github.com/silvance/pixelsentinel/internal/library"
)

// Loopback gating must look at the raw TCP peer (RemoteAddr), not Gin's
// ClientIP (which honours X-Forwarded-For). Anyone on the LAN could send
// "X-Forwarded-For: 127.0.0.1" and bypass the pairing-token check otherwise.
func TestRemoteHostIgnoresHeaderSpoofing(t *testing.T) {
	cases := []struct {
		remoteAddr string
		wantHost   string
		wantLocal  bool
	}{
		{"127.0.0.1:54321", "127.0.0.1", true},
		{"[::1]:54321", "::1", true},
		{"192.168.1.50:54321", "192.168.1.50", false},
		{"10.0.0.5:80", "10.0.0.5", false},
		{"", "", false},
	}
	for _, tc := range cases {
		got := remoteHost(tc.remoteAddr)
		if got != tc.wantHost {
			t.Errorf("remoteHost(%q) = %q, want %q", tc.remoteAddr, got, tc.wantHost)
		}
		if isLoopback(got) != tc.wantLocal {
			t.Errorf("isLoopback(%q) = %v, want %v", got, !tc.wantLocal, tc.wantLocal)
		}
	}
}

// ── Test harness ───────────────────────────────────────────────────────────

const (
	loopbackPeer = "127.0.0.1:50000"
	lanPeer      = "192.168.1.50:50000"
)

type testServer struct {
	t      *testing.T
	engine *gin.Engine
	lib    *library.Library
	root   string // parent of the data dir
	data   string
}

func newTestServer(t *testing.T) *testServer {
	t.Helper()
	gin.SetMode(gin.TestMode)
	root := t.TempDir()
	data := filepath.Join(root, "data")
	lib, err := library.Open(data)
	if err != nil {
		t.Fatalf("library.Open: %v", err)
	}
	engine := gin.New()
	Register(engine.Group("/api/v1"), lib, ServerInfo{Name: "test", Version: "0", DataDir: data})
	return &testServer{t: t, engine: engine, lib: lib, root: root, data: data}
}

type reqOpt func(*http.Request)

func from(peer string) reqOpt      { return func(r *http.Request) { r.RemoteAddr = peer } }
func host(h string) reqOpt         { return func(r *http.Request) { r.Host = h } }
func header(k, v string) reqOpt    { return func(r *http.Request) { r.Header.Set(k, v) } }
func withToken(tok string) reqOpt  { return header("X-PixelSentinel-Token", tok) }
func contentType(ct string) reqOpt { return header("Content-Type", ct) }

// do sends a request that, unless overridden, looks like the bundled UI:
// loopback peer, Host: localhost:7421, no Origin.
func (s *testServer) do(method, target string, body []byte, opts ...reqOpt) *httptest.ResponseRecorder {
	s.t.Helper()
	req := httptest.NewRequest(method, target, bytes.NewReader(body))
	req.RemoteAddr = loopbackPeer
	req.Host = "localhost:7421"
	for _, o := range opts {
		o(req)
	}
	rec := httptest.NewRecorder()
	s.engine.ServeHTTP(rec, req)
	return rec
}

func testPack(t *testing.T, manifestExtra string) []byte {
	t.Helper()
	manifest := `{"version":1,"label":"Room A","capturedAt":"2026-01-01T00:00:00Z",` +
		`"source":"phone:android","files":{"before":"before.jpg","after":"after.jpg"}` +
		manifestExtra + `}`
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for _, e := range [][2]string{
		{"manifest.json", manifest}, {"before.jpg", "before-bytes"}, {"after.jpg", "after-bytes"},
	} {
		w, err := zw.Create(e[0])
		if err != nil {
			t.Fatal(err)
		}
		w.Write([]byte(e[1]))
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

// ── Auth ───────────────────────────────────────────────────────────────────

func TestAuthMatrix(t *testing.T) {
	s := newTestServer(t)
	token := s.lib.PairingToken()

	cases := []struct {
		name string
		opts []reqOpt
		want int
	}{
		{"bundled UI on localhost", nil, http.StatusOK},
		{"bundled UI on 127.0.0.1", []reqOpt{host("127.0.0.1:7421")}, http.StatusOK},
		{"bundled UI on [::1]", []reqOpt{from("[::1]:50000"), host("[::1]:7421")}, http.StatusOK},
		{"native shell on a random port", []reqOpt{host("127.0.0.1:49152")}, http.StatusOK},
		{"same-origin POST-style Origin", []reqOpt{header("Origin", "http://localhost:7421")}, http.StatusOK},
		{"dev server origin", []reqOpt{header("Origin", "http://localhost:3000")}, http.StatusOK},

		{"LAN peer, no token", []reqOpt{from(lanPeer), host("192.168.1.10:7421")}, http.StatusUnauthorized},
		{"LAN peer, wrong token", []reqOpt{from(lanPeer), host("192.168.1.10:7421"), withToken("nope")}, http.StatusUnauthorized},
		{"LAN peer, token", []reqOpt{from(lanPeer), host("192.168.1.10:7421"), withToken(token)}, http.StatusOK},
		{"LAN peer, bearer token", []reqOpt{from(lanPeer), host("192.168.1.10:7421"), header("Authorization", "Bearer "+token)}, http.StatusOK},
		{"LAN peer spoofing X-Forwarded-For", []reqOpt{from(lanPeer), header("X-Forwarded-For", "127.0.0.1")}, http.StatusUnauthorized},
		{"LAN peer spoofing Host", []reqOpt{from(lanPeer), host("localhost:7421")}, http.StatusUnauthorized},

		// The operator's browser is a loopback peer even when another
		// site is the one driving it.
		{"DNS rebinding (foreign Host)", []reqOpt{host("evil.example:7421")}, http.StatusUnauthorized},
		{"cross-site request (foreign Origin)", []reqOpt{header("Origin", "https://evil.example")}, http.StatusUnauthorized},
		{"sandboxed page (Origin: null)", []reqOpt{header("Origin", "null")}, http.StatusUnauthorized},
		{"lookalike host", []reqOpt{host("localhost.evil.example:7421")}, http.StatusUnauthorized},
		{"local reverse proxy still needs the token", []reqOpt{host("sentinel.example.com")}, http.StatusUnauthorized},
		{"local reverse proxy with token", []reqOpt{host("sentinel.example.com"), withToken(token)}, http.StatusOK},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			rec := s.do(http.MethodGet, "/api/v1/cases", nil, tc.opts...)
			if rec.Code != tc.want {
				t.Fatalf("GET /cases = %d, want %d (body %s)", rec.Code, tc.want, rec.Body)
			}
		})
	}
}

// /info is public, but only the local UI may read the token out of it.
func TestInfoOnlyRevealsTokenLocally(t *testing.T) {
	s := newTestServer(t)
	token := s.lib.PairingToken()

	local := s.do(http.MethodGet, "/api/v1/info", nil)
	if local.Code != http.StatusOK || !strings.Contains(local.Body.String(), token) {
		t.Fatalf("local /info = %d %s, want the token", local.Code, local.Body)
	}

	for name, opts := range map[string][]reqOpt{
		"LAN peer":      {from(lanPeer), host("192.168.1.10:7421")},
		"DNS rebinding": {host("evil.example:7421")},
		"cross-site":    {header("Origin", "https://evil.example")},
	} {
		rec := s.do(http.MethodGet, "/api/v1/info", nil, opts...)
		if rec.Code != http.StatusOK {
			t.Errorf("%s: /info = %d, want 200 (it is public)", name, rec.Code)
		}
		body := rec.Body.String()
		if strings.Contains(body, token) || strings.Contains(body, s.data) {
			t.Errorf("%s: /info leaked the token or data dir: %s", name, body)
		}
	}
}

// ── Path traversal ─────────────────────────────────────────────────────────

// Go's http.Server does not clean paths for a custom handler, and Gin
// matches ".." as an ordinary :caseId. Before IDs were validated,
// DELETE /api/v1/cases/.. removed the entire data directory.
func TestTraversalIDsAreRejected(t *testing.T) {
	s := newTestServer(t)
	canary := filepath.Join(s.root, "canary.txt")
	if err := os.WriteFile(canary, []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	cs, err := s.lib.CreateCase("keep", "")
	if err != nil {
		t.Fatal(err)
	}

	for _, tc := range []struct{ method, path string }{
		{http.MethodDelete, "/api/v1/cases/.."},
		{http.MethodDelete, "/api/v1/cases/."},
		{http.MethodGet, "/api/v1/cases/.."},
		{http.MethodGet, "/api/v1/cases/../scans"},
		{http.MethodGet, "/api/v1/cases/../ledger"},
		{http.MethodDelete, "/api/v1/cases/" + cs.ID + "/scans/.."},
		{http.MethodGet, "/api/v1/cases/" + cs.ID + "/scans/../files/meta.json"},
		{http.MethodGet, "/api/v1/cases/../scans/../files/config.json"},
	} {
		rec := s.do(tc.method, tc.path, nil)
		if rec.Code != http.StatusBadRequest {
			t.Errorf("%s %s = %d, want 400 (body %s)", tc.method, tc.path, rec.Code, rec.Body)
		}
	}

	for _, p := range []string{canary, filepath.Join(s.data, "config.json"), filepath.Join(s.data, "cases", cs.ID, "meta.json")} {
		if _, err := os.Stat(p); err != nil {
			t.Errorf("%s did not survive: %v", p, err)
		}
	}
}

func TestErrorsDoNotLeakDataDir(t *testing.T) {
	s := newTestServer(t)
	const missing = "00000000-0000-0000-0000-000000000000"
	for _, path := range []string{
		"/api/v1/cases/" + missing,
		"/api/v1/cases/" + missing + "/scans",
		"/api/v1/cases/" + missing + "/scans/" + missing,
		"/api/v1/cases/" + missing + "/scans/" + missing + "/files/before.jpg",
	} {
		rec := s.do(http.MethodGet, path, nil)
		if rec.Code != http.StatusNotFound {
			t.Errorf("GET %s = %d, want 404", path, rec.Code)
		}
		if strings.Contains(rec.Body.String(), s.root) {
			t.Errorf("GET %s leaked a filesystem path: %s", path, rec.Body)
		}
	}
}

// ── Import ─────────────────────────────────────────────────────────────────

type importResponse struct {
	CaseID string       `json:"caseId"`
	Scan   library.Scan `json:"scan"`
}

func TestImportPackRoundTrip(t *testing.T) {
	s := newTestServer(t)
	token := s.lib.PairingToken()

	// As the phone sends it: off-host, raw zip body, token header.
	rec := s.do(http.MethodPost, "/api/v1/import/pack", testPack(t, ""),
		from(lanPeer), host("192.168.1.10:7421"), withToken(token), contentType("application/zip"))
	if rec.Code != http.StatusCreated {
		t.Fatalf("import = %d, want 201 (body %s)", rec.Code, rec.Body)
	}
	var resp importResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if resp.CaseID == "" || resp.Scan.ID == "" || resp.Scan.Label != "Room A" {
		t.Fatalf("unexpected import response: %+v", resp)
	}

	file := s.do(http.MethodGet, "/api/v1/cases/"+resp.CaseID+"/scans/"+resp.Scan.ID+"/files/before.jpg", nil)
	if file.Code != http.StatusOK || file.Body.String() != "before-bytes" {
		t.Fatalf("fetch before.jpg = %d %q", file.Code, file.Body)
	}

	// Without the token the same upload is refused.
	denied := s.do(http.MethodPost, "/api/v1/import/pack", testPack(t, ""),
		from(lanPeer), host("192.168.1.10:7421"), contentType("application/zip"))
	if denied.Code != http.StatusUnauthorized {
		t.Fatalf("tokenless import = %d, want 401", denied.Code)
	}
}

// A scan ID out of the manifest becomes a directory name.
func TestImportRejectsHostileScanID(t *testing.T) {
	s := newTestServer(t)
	rec := s.do(http.MethodPost, "/api/v1/import/pack",
		testPack(t, `,"scanId":"../../escaped"`), contentType("application/zip"))
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("import = %d, want 400 (body %s)", rec.Code, rec.Body)
	}
	if _, err := os.Stat(filepath.Join(s.data, "escaped")); err == nil {
		t.Fatal("scan directory was created outside the case")
	}
	// The case that was auto-created for this import must not linger.
	if cases, _ := s.lib.ListCases(); len(cases) != 0 {
		t.Fatalf("failed import left %d case(s) behind", len(cases))
	}
}

func TestImportDuplicateScanIsConflict(t *testing.T) {
	s := newTestServer(t)
	cs, err := s.lib.CreateCase("c", "")
	if err != nil {
		t.Fatal(err)
	}
	target := "/api/v1/import/pack?caseId=" + cs.ID
	pack := testPack(t, `,"scanId":"scan-1"`)

	if rec := s.do(http.MethodPost, target, pack, contentType("application/zip")); rec.Code != http.StatusCreated {
		t.Fatalf("first import = %d (body %s)", rec.Code, rec.Body)
	}
	if rec := s.do(http.MethodPost, target, pack, contentType("application/zip")); rec.Code != http.StatusConflict {
		t.Fatalf("second import = %d, want 409 (body %s)", rec.Code, rec.Body)
	}
	// The caller named this case, so a failed import must leave it alone.
	if _, err := s.lib.GetCase(cs.ID); err != nil {
		t.Fatalf("explicitly chosen case was removed: %v", err)
	}
}

func TestImportIntoMissingCaseIsNotFound(t *testing.T) {
	s := newTestServer(t)
	rec := s.do(http.MethodPost, "/api/v1/import/pack?caseId=00000000-0000-0000-0000-000000000000",
		testPack(t, ""), contentType("application/zip"))
	if rec.Code != http.StatusNotFound {
		t.Fatalf("import = %d, want 404 (body %s)", rec.Code, rec.Body)
	}
}
