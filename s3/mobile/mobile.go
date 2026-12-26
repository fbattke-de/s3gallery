// Package mobile is the part of rclone that the gallery app embeds.
// It only ever reads from the remote.
package mobile

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	_ "github.com/rclone/rclone/backend/alias"
	"github.com/rclone/rclone/backend/crypt"
	_ "github.com/rclone/rclone/backend/local"
	_ "github.com/rclone/rclone/backend/s3"
	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/config/configfile"

	"github.com/fbattke-de/s3gallery-index/index"
)

func init() {
	// Every HEAD request costs a full round trip and tells us nothing the index doesn't.
	_ = os.Setenv("RCLONE_S3_NO_HEAD_OBJECT", "true")
	_ = os.Setenv("RCLONE_S3_NO_CHECK_BUCKET", "true")
	ci := fs.GetConfig(context.Background())
	ci.AskPassword = false
	ci.ConnectTimeout = fs.Duration(15 * time.Second)
	ci.Timeout = fs.Duration(60 * time.Second)
	ci.LowLevelRetries = 4
}

// Progress reports bytes received so far; total is -1 when unknown.
type Progress interface {
	OnProgress(done, total int64)
}

// Job makes a transfer cancellable.
type Job struct {
	ctx    context.Context
	cancel context.CancelFunc
}

func NewJob() *Job {
	ctx, cancel := context.WithCancel(context.Background())
	return &Job{ctx, cancel}
}

func (j *Job) Cancel() { j.cancel() }

// IsEncrypted tells whether an rclone.conf is protected by a password.
func IsEncrypted(path string) bool {
	b, err := os.ReadFile(path)
	return err == nil && bytes.Contains(b, []byte("RCLONE_ENCRYPT_V"))
}

// ImportConfig checks an rclone.conf and stores a readable copy at dst.
func ImportConfig(src, dst, password string) error {
	b, err := os.ReadFile(src)
	if err != nil {
		return err
	}
	config.ClearConfigPassword()
	if password != "" {
		if err := config.SetConfigPassword(password); err != nil {
			return err
		}
	}
	defer config.ClearConfigPassword()
	r, err := config.Decrypt(bytes.NewReader(b))
	if err != nil {
		return err
	}
	plain, err := io.ReadAll(r)
	if err != nil {
		return err
	}
	if !bytes.Contains(plain, []byte("[")) || !bytes.Contains(plain, []byte("type")) {
		return errors.New("not an rclone configuration")
	}
	return os.WriteFile(dst, plain, 0o600)
}

// Remotes lists "name<TAB>type" of all usable remotes, one per line.
func Remotes(conf string) (string, error) {
	if err := useConfig(conf); err != nil {
		return "", err
	}
	var out []string
	for _, name := range config.LoadedData().GetSectionList() {
		typ, _ := config.LoadedData().GetValue(name, "type")
		if _, err := fs.Find(typ); err == nil {
			out = append(out, name+"\t"+typ)
		}
	}
	return strings.Join(out, "\n"), nil
}

func useConfig(conf string) error {
	if err := config.SetConfigPath(conf); err != nil {
		return err
	}
	configfile.Install()
	cache.Clear() // rclone would go on using remotes from before
	return config.LoadedData().Load()
}

type Client struct {
	index   fs.Fs
	library fs.Fs

	// for reading parts of encrypted files with a single request
	cipher  *crypt.Cipher
	mu      sync.Mutex
	headers map[string][]byte
}

// NewClient opens the index folder, e.g. "secret:Foto-Index". It does not use the network.
func NewClient(conf, indexRemote string) (*Client, error) {
	if err := useConfig(conf); err != nil {
		return nil, err
	}
	f, err := open(indexRemote)
	if err != nil {
		return nil, err
	}
	c := &Client{index: f, headers: map[string][]byte{}}
	if _, ok := f.(*crypt.Fs); ok {
		_, _, _, m, err := fs.ConfigFs(indexRemote)
		if err != nil {
			return nil, err
		}
		if plain, _ := m.Get("no_data_encryption"); plain != "true" {
			if c.cipher, err = crypt.NewCipher(m); err != nil {
				return nil, err
			}
		}
	}
	return c, nil
}

func open(remote string) (fs.Fs, error) {
	if !strings.Contains(remote, ":") {
		return nil, fmt.Errorf("%q has no remote name", remote)
	}
	f, err := fs.NewFs(context.Background(), remote)
	if errors.Is(err, fs.ErrorIsFile) {
		return nil, fmt.Errorf("%q is a file", remote)
	}
	return f, err
}

// CheckLibrary finds out whether a library can be reached and decrypted, also without an index.
// It returns the number of entries in its top folder and the first few names, one per line.
func CheckLibrary(conf, remote string) (string, error) {
	if err := useConfig(conf); err != nil {
		return "", err
	}
	f, err := open(remote)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	entries, err := f.List(ctx, "")
	if err != nil {
		return "", err
	}
	if len(entries) == 0 {
		// rclone leaves out names that it can't decrypt
		if c, ok := f.(*crypt.Fs); ok {
			if raw, err := c.UnWrap().List(ctx, ""); err == nil && len(raw) > 0 {
				return "", errors.New("the folder has content, but it cannot be decrypted: check password, password2 and filename_encryption")
			}
		}
		return "", errors.New("the folder is empty: check bucket and path in the remote")
	}
	if err := checkContent(ctx, f, entries); err != nil {
		return "", err
	}
	sort.Sort(entries)
	out := []string{strconv.Itoa(len(entries))}
	for _, e := range entries {
		if !strings.HasPrefix(e.Remote(), ".") && len(out) <= 5 {
			out = append(out, e.Remote())
		}
	}
	return strings.Join(out, "\n"), nil
}

// checkContent reads the start of the first file it finds within a few folders.
func checkContent(ctx context.Context, f fs.Fs, entries fs.DirEntries) error {
	for range 5 {
		dir := ""
		for _, e := range entries {
			if o, ok := e.(fs.Object); ok && o.Size() > 0 {
				r, err := o.Open(ctx)
				if err != nil {
					return fmt.Errorf("%s: %w", o.Remote(), err)
				}
				defer func() { _ = r.Close() }()
				if _, err = io.ReadFull(r, make([]byte, 1)); err != nil {
					return fmt.Errorf("%s: %w", o.Remote(), err)
				}
				return nil
			}
			if _, ok := e.(fs.Directory); ok {
				dir = e.Remote()
			}
		}
		if dir == "" {
			return nil
		}
		var err error
		if entries, err = f.List(ctx, dir); err != nil {
			return err
		}
	}
	return nil
}

// IsNotFound tells whether an error means that the file does not exist.
func IsNotFound(message string) bool {
	return strings.Contains(message, fs.ErrorObjectNotFound.Error()) || strings.Contains(message, fs.ErrorDirNotFound.Error())
}

// SetLibrary sets where the originals are; the manifest names it.
func (c *Client) SetLibrary(remote string) error {
	f, err := open(remote)
	if err == nil {
		c.library = f
	}
	return err
}

// Manifest downloads the manifest and returns its JSON.
func (c *Client) Manifest() (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	o, err := c.index.NewObject(ctx, index.ManifestName)
	if err != nil {
		return "", err
	}
	r, err := o.Open(ctx)
	if err != nil {
		return "", err
	}
	defer func() { _ = r.Close() }()
	b, err := io.ReadAll(io.LimitReader(r, 1<<20))
	return string(b), err
}

// FetchIndexFile downloads a file of the index folder.
func (c *Client) FetchIndexFile(path, dest string, size int64, job *Job, p Progress) error {
	return fetch(opener(c.index, path), path, dest, size, job, p)
}

// FetchPart downloads a part of a file of the index folder, for example one picture of a pack.
func (c *Client) FetchPart(path, dest string, offset, size int64, job *Job) error {
	open := func(ctx context.Context) (io.ReadCloser, error) { return c.openPart(ctx, path, offset, size) }
	return fetch(open, path, dest, size, job, nil)
}

func (c *Client) openPart(ctx context.Context, path string, offset, size int64) (io.ReadCloser, error) {
	if c.cipher == nil {
		return openRange(ctx, c.index, path, offset, offset+size-1)
	}
	// Decryption needs the first bytes of the file. rclone requests them every time, here they are kept.
	f := c.index.(*crypt.Fs)
	name := f.EncryptFileName(path)
	open := func(ctx context.Context, start, limit int64) (io.ReadCloser, error) {
		if start == 0 && limit == headerSize {
			c.mu.Lock()
			h := c.headers[path]
			c.mu.Unlock()
			if h == nil {
				r, err := openRange(ctx, f.UnWrap(), name, 0, headerSize-1)
				if err != nil {
					return nil, err
				}
				h, err = io.ReadAll(io.LimitReader(r, headerSize))
				_ = r.Close()
				if err != nil {
					return nil, err
				}
				c.mu.Lock()
				c.headers[path] = h
				c.mu.Unlock()
			}
			return io.NopCloser(bytes.NewReader(h)), nil
		}
		return openRange(ctx, f.UnWrap(), name, start, start+limit-1)
	}
	return c.cipher.DecryptDataSeek(ctx, open, offset, size)
}

// headerSize is the length of magic and nonce at the start of an encrypted file.
const headerSize = 32

func openObject(ctx context.Context, f fs.Fs, path string) (io.ReadCloser, error) {
	o, err := f.NewObject(ctx, path)
	if err != nil {
		return nil, err
	}
	return o.Open(ctx)
}

func openRange(ctx context.Context, f fs.Fs, path string, start, end int64) (io.ReadCloser, error) {
	o, err := f.NewObject(ctx, path)
	if err != nil {
		return nil, err
	}
	var opt fs.OpenOption = &fs.RangeOption{Start: start, End: end}
	if o.Size() <= 0 {
		// S3 without the extra request for the size: rclone would drop a RangeOption.
		opt = &fs.HTTPOption{Key: "Range", Value: fmt.Sprintf("bytes=%d-%d", start, end)}
	}
	return o.Open(ctx, opt)
}

func opener(f fs.Fs, path string) func(context.Context) (io.ReadCloser, error) {
	return func(ctx context.Context) (io.ReadCloser, error) { return openObject(ctx, f, path) }
}

// FetchOriginal downloads a file of the library.
func (c *Client) FetchOriginal(path, dest string, size int64, job *Job, p Progress) error {
	if c.library == nil {
		return errors.New("library not set")
	}
	return fetch(opener(c.library, path), path, dest, size, job, p)
}

// fetch writes to a temporary name first, so dest is always complete.
// size is the expected size, or -1 when unknown.
func fetch(open func(context.Context) (io.ReadCloser, error), path, dest string, size int64, job *Job, p Progress) error {
	ctx := context.Background()
	if job != nil {
		ctx = job.ctx
	}
	if err := os.MkdirAll(filepath.Dir(dest), 0o700); err != nil {
		return err
	}
	var err error
	for try := 0; try < 3; try++ {
		if try > 0 {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(time.Duration(try) * time.Second):
			}
		}
		if err = fetchOnce(ctx, open, path, dest, size, p); err == nil || ctx.Err() != nil ||
			errors.Is(err, fs.ErrorObjectNotFound) {
			return err
		}
	}
	return err
}

func fetchOnce(ctx context.Context, open func(context.Context) (io.ReadCloser, error), path, dest string, size int64, p Progress) (err error) {
	r, err := open(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = r.Close() }()
	tmp, err := os.CreateTemp(filepath.Dir(dest), ".part-*")
	if err != nil {
		return err
	}
	defer func() {
		_ = tmp.Close()
		if err != nil {
			_ = os.Remove(tmp.Name())
		}
	}()
	n, err := io.Copy(&progressWriter{w: tmp, total: size, p: p}, r)
	if err != nil {
		return err
	}
	if size >= 0 && n != size {
		return fmt.Errorf("%s: got %d of %d bytes", path, n, size)
	}
	if err = tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), dest)
}

// Stream reads an original from any position, so videos start without a full download.
type Stream struct {
	r      io.ReadCloser
	cancel context.CancelFunc
}

func (c *Client) OpenOriginal(path string, offset int64) (*Stream, error) {
	if c.library == nil {
		return nil, errors.New("library not set")
	}
	ctx, cancel := context.WithCancel(context.Background())
	o, err := c.library.NewObject(ctx, path)
	if err != nil {
		cancel()
		return nil, err
	}
	var opts []fs.OpenOption
	if offset > 0 {
		opts = append(opts, &fs.SeekOption{Offset: offset})
	}
	r, err := o.Open(ctx, opts...)
	if err != nil {
		cancel()
		return nil, err
	}
	return &Stream{r, cancel}, nil
}

// Read returns up to max bytes; an empty result means the end of the file.
func (s *Stream) Read(max int) ([]byte, error) {
	b := make([]byte, max)
	n, err := io.ReadAtLeast(s.r, b, 1)
	if err == io.EOF {
		return nil, nil
	}
	return b[:n], err
}

func (s *Stream) Close() {
	s.cancel()
	_ = s.r.Close()
}

type progressWriter struct {
	w           io.Writer
	p           Progress
	done, total int64
	last        time.Time
}

func (w *progressWriter) Write(b []byte) (int, error) {
	n, err := w.w.Write(b)
	w.done += int64(n)
	if w.p != nil && time.Since(w.last) > 100*time.Millisecond {
		w.last = time.Now()
		w.p.OnProgress(w.done, w.total)
	}
	return n, err
}
