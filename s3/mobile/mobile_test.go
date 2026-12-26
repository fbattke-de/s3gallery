package mobile

import (
	"bytes"
	"context"
	"crypto/rand"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/rclone/rclone/fs/config/obscure"
)

// startS3 runs "rclone serve s3" behind a proxy that records requests.
func startS3(t *testing.T, dir string) (endpoint string, requests func() []string) {
	if _, err := exec.LookPath("rclone"); err != nil {
		t.Skip("rclone is not installed")
	}
	const addr = "127.0.0.1:19917"
	cmd := exec.Command("rclone", "serve", "s3", "--auth-key", "key,secret", "--addr", addr, dir)
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = cmd.Process.Kill(); _ = cmd.Wait() })
	for range 100 {
		if r, err := http.Get("http://" + addr); err == nil {
			_ = r.Body.Close()
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	target, _ := url.Parse("http://" + addr)
	var mu sync.Mutex
	var log []string
	rp := &httputil.ReverseProxy{Rewrite: func(r *httputil.ProxyRequest) {
		r.SetURL(target)
		r.Out.Host = r.In.Host // part of the signature
	}}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		log = append(log, r.Method+" "+r.Header.Get("Range"))
		mu.Unlock()
		rp.ServeHTTP(w, r)
	}))
	t.Cleanup(srv.Close)
	return srv.URL, func() []string {
		mu.Lock()
		defer mu.Unlock()
		l := log
		log = nil
		return l
	}
}

func TestEncryptedS3(t *testing.T) {
	dir := t.TempDir()
	s3dir := filepath.Join(dir, "s3")
	_ = os.MkdirAll(filepath.Join(s3dir, "bucket"), 0o755)
	endpoint, requests := startS3(t, s3dir)
	conf := filepath.Join(dir, "rclone.conf")
	// no password2, default file name encryption, library in the root of the remote
	text := "[store]\ntype = s3\nprovider = Rclone\naccess_key_id = key\nsecret_access_key = secret\nendpoint = " + endpoint +
		"\n[secret]\ntype = crypt\nremote = store:bucket/photos\npassword = " + obscure.MustObscure("password") + "\n[other]\ntype = dropbox\n"
	if err := os.WriteFile(conf, []byte(text), 0o600); err != nil {
		t.Fatal(err)
	}
	lib := filepath.Join(dir, "lib")
	photo := make([]byte, 300_000)
	_, _ = rand.Read(photo)
	for name, b := range map[string][]byte{"2020/Ausflug ä #1/IMG 1.jpg": photo, ".s3gallery/previews/a.pack": photo, ".s3gallery/manifest.json": []byte(`{"version":1}`)} {
		p := filepath.Join(lib, name)
		_ = os.MkdirAll(filepath.Dir(p), 0o755)
		_ = os.WriteFile(p, b, 0o644)
	}
	if out, err := exec.Command("rclone", "--config", conf, "sync", lib, "secret:").CombinedOutput(); err != nil {
		t.Fatalf("%v %s", err, out)
	}

	// protect the configuration with a password and import it again
	enc := filepath.Join(dir, "enc.conf")
	_ = os.WriteFile(enc, []byte(text), 0o600)
	c := exec.Command("rclone", "--config", enc, "config", "encryption", "set", "--password-command", "echo password2")
	if out, err := c.CombinedOutput(); err != nil {
		t.Fatalf("%v %s", err, out)
	}
	if !IsEncrypted(enc) || IsEncrypted(conf) {
		t.Fatal("IsEncrypted")
	}
	imported := filepath.Join(dir, "imported.conf")
	if err := ImportConfig(enc, imported, "wrong"); err == nil {
		t.Fatal("wrong password accepted")
	}
	if err := ImportConfig(enc, imported, "password2"); err != nil {
		t.Fatal(err)
	}
	remotes, err := Remotes(imported)
	if err != nil || remotes != "store\ts3\nsecret\tcrypt" {
		t.Fatalf("%q %v", remotes, err)
	}

	requests()
	cl, err := NewClient(imported, "secret:.s3gallery")
	if err != nil {
		t.Fatal(err)
	}
	if err := cl.SetLibrary("secret:"); err != nil {
		t.Fatal(err)
	}
	if r := requests(); len(r) != 0 {
		t.Errorf("opening should not need the network: %q", r)
	}
	if m, err := cl.Manifest(); err != nil || m != `{"version":1}` {
		t.Fatalf("%q %v", m, err)
	}
	if r := requests(); len(r) != 1 {
		t.Errorf("manifest should take one request: %q", r)
	}
	dest := filepath.Join(dir, "cache", "a", "IMG 1.jpg")
	if err := cl.FetchOriginal("2020/Ausflug ä #1/IMG 1.jpg", dest, int64(len(photo)), NewJob(), nil); err != nil {
		t.Fatal(err)
	}
	if r := requests(); len(r) != 1 {
		t.Errorf("a photo should take one request: %q", r)
	}
	if b, _ := os.ReadFile(dest); !bytes.Equal(b, photo) {
		t.Error("photo differs")
	}
	// parts of a pack: at the start, inside a block and across blocks
	for i, part := range [][2]int64{{100, 50}, {0, 70_000}, {131_000, 150_000}} {
		if err := cl.FetchPart("previews/a.pack", dest+".part", part[0], part[1], nil); err != nil {
			t.Fatal(err)
		}
		if b, _ := os.ReadFile(dest + ".part"); !bytes.Equal(b, photo[part[0]:][:part[1]]) {
			t.Errorf("part %v differs", part)
		}
		want := 1
		if i == 0 {
			want = 2 // once per pack for its header
		}
		if r := requests(); len(r) != want {
			t.Errorf("part %v: %q", part, r)
		} else if !strings.HasPrefix(r[0], "GET bytes=") {
			t.Errorf("part %v loads the whole file: %q", part, r)
		}
	}
	st, err := cl.OpenOriginal("2020/Ausflug ä #1/IMG 1.jpg", 200_123)
	if err != nil {
		t.Fatal(err)
	}
	var got []byte
	for {
		b, err := st.Read(50_000)
		if err != nil {
			t.Fatal(err)
		}
		if len(b) == 0 {
			break
		}
		got = append(got, b...)
	}
	st.Close()
	if !bytes.Equal(got, photo[200_123:]) {
		t.Errorf("stream differs: %d bytes", len(got))
	}
	t.Logf("seek requests: %q", requests())
	if err := cl.FetchOriginal("gone.jpg", dest+"2", -1, nil, nil); err == nil || !strings.Contains(err.Error(), "not found") {
		t.Errorf("missing file: %v", err)
	}
	left, _ := filepath.Glob(filepath.Join(filepath.Dir(dest), ".part-*"))
	if len(left) != 0 {
		t.Error("temporary files left behind")
	}
	j := NewJob()
	j.Cancel()
	if err := cl.FetchOriginal("2020/Ausflug ä #1/IMG 1.jpg", dest+"3", -1, j, nil); err == nil {
		t.Error("cancelled job must fail")
	}
	_ = context.Background
}
