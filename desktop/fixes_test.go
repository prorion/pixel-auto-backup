package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestHashChangedSourceReportsConflict(t *testing.T) {
	root := t.TempDir()
	file := filepath.Join(root, "clip.mp4")
	if err := os.WriteFile(file, []byte("original"), 0600); err != nil {
		t.Fatal(err)
	}
	files, _, err := scan(root)
	if err != nil || len(files) != 1 {
		t.Fatal(err)
	}
	s := newState()
	s.Settings.Root, s.Settings.ReserveGB, s.Files, s.Device, s.Running = root, 0, files, "registered-device", true
	s.reserve(GB)
	c := &controller{s: s, statePath: filepath.Join(t.TempDir(), "job.json"), key: "k", report: report{Accessible: true}}
	if err := os.WriteFile(file, []byte("changed after the scan"), 0600); err != nil {
		t.Fatal(err)
	}
	for c.hashNext() {
	}
	r := httptest.NewRequest("GET", "/v1/file/"+files[0].ID, nil)
	r.Header.Set("Authorization", "Bearer k")
	r.Header.Set("X-Device", s.Device)
	w := httptest.NewRecorder()
	c.phone().ServeHTTP(w, r)
	if w.Code != 409 || c.s.Files[0].SHA != "" {
		t.Fatalf("changed source: %d %q", w.Code, c.s.Files[0].SHA)
	}
	// The error is reported once; the next request asks for a fresh attempt.
	w = httptest.NewRecorder()
	c.phone().ServeHTTP(w, r.Clone(r.Context()))
	if w.Code != 503 {
		t.Fatalf("retry after a failed hash: %d", w.Code)
	}
}

func TestUnpairRotatesTokenAndReleasesBatch(t *testing.T) {
	dir := t.TempDir()
	s := newState()
	s.Settings.ReserveGB = 0
	s.Device = "first-pixel-instance"
	s.Files = []*video{{ID: "a", Size: 10}, {ID: "b", Size: 10}, {ID: "c", Size: 10}}
	s.reserve(1000)
	s.apply(report{Batch: 1, Files: map[string]int{"a": copied, "b": verified}})
	tokenPath := filepath.Join(dir, "pair.token")
	c := &controller{s: s, statePath: filepath.Join(dir, "job.json"), key: "old-token", tokenPath: tokenPath}

	c.s.Running = true
	if err := c.unpair(); err == nil {
		t.Fatal("unpaired while running")
	}
	c.s.Running = false
	if err := c.unpair(); err != nil {
		t.Fatal(err)
	}
	saved, err := os.ReadFile(tokenPath)
	if err != nil || string(saved) != c.key || c.key == "old-token" {
		t.Fatalf("token not rotated: %q %v", saved, err)
	}
	if c.s.Device != "" || c.s.Active != nil {
		t.Fatalf("still bound: %q %+v", c.s.Device, c.s.Active)
	}
	stages := map[string]int{}
	for _, v := range c.s.Files {
		stages[v.ID] = v.Stage
	}
	if stages["a"] != queued || stages["b"] != verified || stages["c"] != queued {
		t.Fatalf("stages after unpair: %v", stages)
	}

	server := httptest.NewServer(c.phone())
	defer server.Close()
	sync := func(token, device string) int {
		req, _ := http.NewRequest("POST", server.URL+"/v1/sync", strings.NewReader(`{"version":3}`))
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("X-Device", device)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		return res.StatusCode
	}
	if code := sync("old-token", "first-pixel-instance"); code != 401 {
		t.Fatalf("old token still works: %d", code)
	}
	if code := sync(c.key, "first-pixel-instance"); code != 409 {
		t.Fatalf("token alone claimed the unpaired profile: %d", code)
	}
}

func TestSyncSendsJobID(t *testing.T) {
	s := newState()
	s.Device = "job-pixel-instance"
	c := &controller{s: s, statePath: filepath.Join(t.TempDir(), "job.json"), key: "k"}
	r := httptest.NewRequest("POST", "/v1/sync", strings.NewReader(`{"version":3}`))
	r.Header.Set("Authorization", "Bearer k")
	r.Header.Set("X-Device", s.Device)
	w := httptest.NewRecorder()
	c.phone().ServeHTTP(w, r)
	var body map[string]any
	if err := json.NewDecoder(w.Body).Decode(&body); err != nil || body["job"] != s.Job || len(s.Job) != 16 {
		t.Fatalf("job id: %v %v", body["job"], err)
	}
}

func TestJobIDSurvivesReloadAndOldFiles(t *testing.T) {
	path := filepath.Join(t.TempDir(), "job.json")
	if err := os.WriteFile(path, []byte(`{"sequence":4,"settings":{"batchGB":50}}`), 0600); err != nil {
		t.Fatal(err)
	}
	old, err := loadState(path)
	if err != nil || len(old.Job) != 16 || old.Sequence != 4 {
		t.Fatalf("old file: %+v %v", old, err)
	}
	if err := store(path, old); err != nil {
		t.Fatal(err)
	}
	again, err := loadState(path)
	if err != nil || again.Job != old.Job {
		t.Fatal("job id changed across reloads")
	}
	if newState().Job == newState().Job {
		t.Fatal("job ids repeat")
	}
}

func TestPairingAttemptDoesNotCancelAnother(t *testing.T) {
	c, server := pairFixture(t)
	issued, _, err := c.issuePair()
	if err != nil {
		t.Fatal(err)
	}
	phone := clientProof(t, server, issued, pairDevice, c.pin)
	clientProof(t, server, "ZZZ-ZZZ", "someone-else-on-the-lan", c.pin) // a stray attempt in between
	if status, result := pairRequest(t, server, "POST", "/v1/pair", phone); status != 200 || result["token"] != c.key {
		t.Fatalf("phone pairing cancelled: %d", status)
	}
}

func TestDiscoveryReply(t *testing.T) {
	pin := strings.Repeat("ab", 32)
	request := []byte(discoveryRequest + pin[:20] + strings.Repeat(" ", 40))
	reply := discoveryReply(request, pin, 47626)
	if string(reply) != discoveryAnswer+pin[:20]+" 47626" {
		t.Fatalf("reply: %q", reply)
	}
	if discoveryReply([]byte(discoveryRequest+strings.Repeat("0", 20)+strings.Repeat(" ", 40)), pin, 47626) != nil {
		t.Fatal("answered for another PC")
	}
	if discoveryReply([]byte(discoveryRequest+pin[:20]), pin, 47626) != nil {
		t.Fatal("answer larger than the request")
	}
}
