package vault

// The contract between this package and the phone app's second implementation
// of the vault format (apps/android/core/src/main/kotlin/…/core/vault).
//
// Two directions, both committed under apps/android/core/src/test/resources/vectors:
//
//   go/      written here, by the real code: primitive vectors (Argon2id, HKDF,
//            AES-GCM, the erasure code, zstd frames, recovery codes), a whole
//            vault on six local-folder accounts with files at three widths, and
//            a recovery kit. The Kotlin tests must open, rebuild and import them
//            byte for byte (VaultVectorsTest.kt).
//   kotlin/  written by the Kotlin tests: a vault the phone made from nothing,
//            and a copy of go/vault the phone uploaded to, deleted from and made
//            a folder in. TestReadsKotlinVectors below must open every one of
//            them with this package, read every file back to its SHA-256, and
//            find what the phone did not touch exactly as it was.
//
// Regenerate the Go half with
//
//   SAND_ANDROID_VECTORS_OUT=apps/android/core/src/test/resources/vectors/go \
//     go test ./internal/vault -run TestWriteAndroidVectors -count=1
//
// (relative to the repository root; the test resolves it), and the Kotlin half
// with ./gradlew :core:test -Psand.writeVectors=… — see apps/android/README.md.
// CI regenerates both into a scratch directory and runs each side against the
// other's fresh output, so neither committed set can go stale unnoticed.

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"io"
	"math/rand/v2"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"github.com/chinmay28/SandHarbor/internal/archive"
	"github.com/chinmay28/SandHarbor/internal/compress"
	"github.com/chinmay28/SandHarbor/internal/crypto"
	"github.com/chinmay28/SandHarbor/internal/provider"
	"github.com/chinmay28/SandHarbor/internal/splitter"
)

const (
	vectorPassword = "phone and server, one format"
	vectorInstance = "go-vectors"
	vectorChunk    = 4096
)

type vectorFile struct {
	Path   string `json:"path"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
	Scheme string `json:"scheme"`
	// Content is the file itself, base64, for the files small enough to carry.
	Content string `json:"content,omitempty"`
}

type vectorExpect struct {
	Password string       `json:"password"`
	Instance string       `json:"instance"`
	Files    []vectorFile `json:"files"`
	Absent   []string     `json:"absent,omitempty"`
	Folders  []string     `json:"folders,omitempty"`
	KitCode  string       `json:"kit_code,omitempty"`
	MovieKey string       `json:"movie_key,omitempty"`
}

func repoRoot(t *testing.T) string {
	t.Helper()
	wd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	return filepath.Join(wd, "..", "..")
}

// vectorBytes is deterministic content, so a regeneration changes ciphertext
// (fresh nonces, salts and IDs) but never what the files hold.
func vectorBytes(seed uint64, n int) []byte {
	r := rand.New(rand.NewPCG(seed, seed*7+1))
	out := make([]byte, n)
	for i := range out {
		// Mostly text-like bytes, so zstd has something to find.
		if r.IntN(4) == 0 {
			out[i] = byte(r.IntN(256))
		} else {
			out[i] = "sand vault "[r.IntN(11)]
		}
	}
	return out
}

func hexs(b []byte) string { return hex.EncodeToString(b) }

func TestWriteAndroidVectors(t *testing.T) {
	out := os.Getenv("SAND_ANDROID_VECTORS_OUT")
	if out == "" {
		t.Skip("set SAND_ANDROID_VECTORS_OUT to write the phone app's Go vectors")
	}
	if !filepath.IsAbs(out) {
		out = filepath.Join(repoRoot(t), out)
	}
	if err := os.RemoveAll(out); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(out, 0o755); err != nil {
		t.Fatal(err)
	}
	writePrimitiveVectors(t, filepath.Join(out, "primitives.json"))
	writeVaultVectors(t, out)
}

func writeJSON(t *testing.T, path string, v any) {
	t.Helper()
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, append(data, '\n'), 0o644); err != nil {
		t.Fatal(err)
	}
}

func writePrimitiveVectors(t *testing.T, path string) {
	type argon struct {
		Password string `json:"password"`
		Salt     string `json:"salt"`
		Time     uint32 `json:"time"`
		Memory   uint32 `json:"memory"`
		Threads  uint8  `json:"threads"`
		Key      string `json:"key"`
	}
	type chunkKey struct {
		Master  string `json:"master"`
		Archive string `json:"archive"`
		Chunk   uint32 `json:"chunk"`
		Key     string `json:"key"`
	}
	type purposeKey struct {
		Master  string `json:"master"`
		Purpose string `json:"purpose"`
		Key     string `json:"key"`
	}
	type gcm struct {
		Key        string `json:"key"`
		Nonce      string `json:"nonce"`
		AAD        string `json:"aad"`
		Plaintext  string `json:"plaintext"`
		Ciphertext string `json:"ciphertext"`
	}
	type erasure struct {
		Data   int      `json:"data"`
		Total  int      `json:"total"`
		Input  string   `json:"input"`
		Shards []string `json:"shards"`
	}
	type frame struct {
		Plain string `json:"plain"`
		Frame string `json:"frame"`
	}
	type code struct {
		Typed      string `json:"typed"`
		Normalized string `json:"normalized"`
	}
	var doc struct {
		Argon2     []argon      `json:"argon2"`
		ChunkKeys  []chunkKey   `json:"chunk_keys"`
		PurposeKey []purposeKey `json:"purpose_keys"`
		GCM        []gcm        `json:"gcm"`
		Erasure    []erasure    `json:"erasure"`
		Zstd       []frame      `json:"zstd"`
		KitCodes   []code       `json:"kit_codes"`
		BadCodes   []string     `json:"bad_kit_codes"`
	}

	for _, a := range []struct {
		pw string
		p  crypto.Argon2Params
	}{
		{"correct horse battery staple", crypto.DefaultArgon2Params()},
		{"pässwörd ✓", crypto.Argon2Params{Time: 1, Memory: 64, Threads: 1, KeyLen: 32}},
		{"", crypto.Argon2Params{Time: 2, Memory: 256, Threads: 2, KeyLen: 32}},
	} {
		salt := vectorBytes(uint64(len(a.pw))+11, 16)
		doc.Argon2 = append(doc.Argon2, argon{
			Password: a.pw, Salt: base64.StdEncoding.EncodeToString(salt),
			Time: a.p.Time, Memory: a.p.Memory, Threads: a.p.Threads,
			Key: hexs(crypto.DeriveKey(a.pw, salt, a.p)),
		})
	}

	for i, chunk := range []uint32{0, 1, 255, 1 << 20, 0xffffffff} {
		master := vectorBytes(uint64(100+i), 32)
		var id [16]byte
		copy(id[:], vectorBytes(uint64(200+i), 16))
		key, err := crypto.DeriveChunkKey(master, id, chunk)
		if err != nil {
			t.Fatal(err)
		}
		doc.ChunkKeys = append(doc.ChunkKeys, chunkKey{Master: hexs(master), Archive: hexs(id[:]), Chunk: chunk, Key: hexs(key)})
	}
	master := vectorBytes(300, 32)
	purpose, err := crypto.DerivePurposeKey(master, "sand-read-history-v1")
	if err != nil {
		t.Fatal(err)
	}
	doc.PurposeKey = append(doc.PurposeKey, purposeKey{Master: hexs(master), Purpose: "sand-read-history-v1", Key: hexs(purpose)})

	for i, n := range []int{0, 1, 1000} {
		key, nonce, aad, pt := vectorBytes(uint64(400+i), 32), vectorBytes(uint64(500+i), 12), vectorBytes(uint64(600+i), i*20), vectorBytes(uint64(700+i), n)
		ct, err := crypto.Encrypt(key, nonce, pt, aad)
		if err != nil {
			t.Fatal(err)
		}
		doc.GCM = append(doc.GCM, gcm{Key: hexs(key), Nonce: hexs(nonce), AAD: hexs(aad), Plaintext: hexs(pt), Ciphertext: hexs(ct)})
	}

	for _, s := range []struct{ k, n, size int }{
		{2, 3, 0}, {2, 3, 1}, {2, 3, 7}, {2, 3, 1001}, {4, 6, 1001}, {3, 5, 64},
		{6, 9, 4096}, {2, 5, 333}, {6, 10, 17}, {20, 30, 999},
	} {
		input := vectorBytes(uint64(s.k*1000+s.n*10+s.size), s.size)
		shards, err := splitter.Encode(input, s.k, s.n)
		if err != nil {
			t.Fatal(err)
		}
		e := erasure{Data: s.k, Total: s.n, Input: hexs(input)}
		for _, sh := range shards {
			e.Shards = append(e.Shards, hexs(sh))
		}
		doc.Erasure = append(doc.Erasure, e)
	}

	for _, n := range []int{0, 1, 100, 70000} {
		plain := vectorBytes(uint64(800+n), n)
		f, err := compress.Compress(plain)
		if err != nil {
			t.Fatal(err)
		}
		doc.Zstd = append(doc.Zstd, frame{Plain: hexs(plain), Frame: hexs(f)})
	}

	for i := 0; i < 4; i++ {
		c, err := NewKitCode()
		if err != nil {
			t.Fatal(err)
		}
		typed := c
		switch i {
		case 1:
			typed = strings.ToLower(c)
		case 2:
			typed = strings.ReplaceAll(strings.ReplaceAll(c, "1", "l"), "0", "O")
		case 3:
			typed = " " + strings.ReplaceAll(c, "-", " ") + "\n"
		}
		norm, err := NormalizeKitCode(typed)
		if err != nil {
			t.Fatalf("%q: %v", typed, err)
		}
		doc.KitCodes = append(doc.KitCodes, code{Typed: typed, Normalized: norm})
	}
	good := doc.KitCodes[0].Normalized
	// One symbol changed (the check symbol catches it), one too few, one foreign character.
	swapped := []byte(good)
	if swapped[3] == 'A' {
		swapped[3] = 'B'
	} else {
		swapped[3] = 'A'
	}
	for _, bad := range []string{string(swapped), good[:24], good[:10] + "U" + good[11:]} {
		if _, err := NormalizeKitCode(bad); err == nil {
			continue // a substitution the check symbol happens not to see; skip it
		}
		doc.BadCodes = append(doc.BadCodes, bad)
	}

	writeJSON(t, path, &doc)
}

// writeVaultVectors makes a vault the way a server would — six local-folder
// accounts at relative paths, so the copy under vectors/ is self-contained —
// and records what a reader must find in it.
func writeVaultVectors(t *testing.T, out string) {
	work := t.TempDir()
	t.Chdir(work)

	v, err := Open(filepath.Join(work, "vault.sand"))
	if err != nil {
		t.Fatal(err)
	}
	v.SetInstance(vectorInstance)
	if err := v.Init(vectorPassword, PolicyStrict); err != nil {
		t.Fatal(err)
	}
	v.flights.settle = -1
	v.chunkSize = vectorChunk
	t.Cleanup(v.AwaitReadHistory)
	t.Cleanup(v.AwaitBackupSync)
	if err := os.MkdirAll("cloud", 0o700); err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	var ids []string
	for i := 0; i < 6; i++ {
		name := string(rune('a' + i))
		cfg, err := v.AddProvider(ctx, provider.Config{
			Kind: provider.KindLocal, Name: "cloud-" + name,
			Options: map[string]string{"path": "cloud/" + name},
		})
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, cfg.ID)
	}
	if err := v.SetMovieAPIKey("not-a-real-film-database-key"); err != nil {
		t.Fatal(err)
	}

	expect := vectorExpect{Password: vectorPassword, Instance: vectorInstance, MovieKey: "not-a-real-film-database-key"}
	put := func(dir, name string, data []byte, accounts []string, scheme archive.Scheme) {
		t.Helper()
		e, _, err := v.Upload(ctx, MainScope, dir, name, data, UploadOptions{Accounts: accounts, Scheme: scheme})
		if err != nil {
			t.Fatalf("upload %s: %v", name, err)
		}
		sum := sha256.Sum256(data)
		f := vectorFile{Path: e.Path(), Size: int64(len(data)), SHA256: hexs(sum[:]), Scheme: e.Scheme().String()}
		if len(data) <= 256 {
			f.Content = base64.StdEncoding.EncodeToString(data)
		}
		expect.Files = append(expect.Files, f)
	}
	if err := v.Mkdir(MainScope, "/Photos"); err != nil {
		t.Fatal(err)
	}
	put("/", "small.txt", []byte("Hello from the server. Every shard of this file was cut by Go.\n"), ids[:3], archive.Scheme{})
	put("/Photos", "sea.bin", vectorBytes(1, 10_000), ids[:3], archive.Scheme{})
	put("/Photos", "wide.bin", vectorBytes(2, 20_000), ids, archive.Scheme{})
	put("/", "five.bin", vectorBytes(3, 9_000), ids[:5], archive.Scheme{Data: 3, Total: 5})
	put("/", "empty.txt", nil, ids[3:], archive.Scheme{})

	// A file that existed and was deleted, so the index carries a tombstone.
	gone, _, err := v.Upload(ctx, MainScope, "/", "gone.txt", []byte("deleted"), UploadOptions{Accounts: ids[:3]})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := v.Delete(ctx, gone.ID); err != nil {
		t.Fatal(err)
	}
	expect.Absent = []string{"/gone.txt"}
	if err := v.Mkdir(MainScope, "/Empty/Inside"); err != nil {
		t.Fatal(err)
	}
	expect.Folders = []string{"/Empty", "/Empty/Inside", "/Photos"}

	if _, err := v.SyncManifestBackup(ctx, false); err != nil {
		t.Fatal(err)
	}
	v.AwaitBackupSync()

	var kit bytes.Buffer
	fp, err := v.ExportKit(KitExportOptions{}, &kit)
	if err != nil {
		t.Fatal(err)
	}
	expect.KitCode = fp.Code
	v.AwaitBackupSync()
	v.AwaitReadHistory()
	v.Lock()

	dst := filepath.Join(out, "vault")
	if err := copyTree(work, dst, func(rel string) bool {
		return !strings.HasSuffix(rel, ".reads") && !strings.HasPrefix(filepath.Base(rel), ".sand-") &&
			filepath.Base(rel) != "machine.json"
	}); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(out, "kit"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(out, "kit", "kit.zip"), kit.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
	writeJSON(t, filepath.Join(out, "expect.json"), &expect)
}

func copyTree(src, dst string, keep func(rel string) bool) error {
	return filepath.WalkDir(src, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(src, path)
		if rel != "." && !keep(rel) {
			if d.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		target := filepath.Join(dst, rel)
		if d.IsDir() {
			return os.MkdirAll(target, 0o755)
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		return os.WriteFile(target, data, 0o644)
	})
}

// kotlinVectorDir is where the Kotlin tests leave the vaults they wrote, or
// SAND_KOTLIN_VECTORS for a freshly written set (CI).
func kotlinVectorDir(t *testing.T) string {
	if dir := os.Getenv("SAND_KOTLIN_VECTORS"); dir != "" {
		return dir
	}
	return filepath.Join(repoRoot(t), "apps", "android", "core", "src", "test", "resources", "vectors", "kotlin")
}

// TestReadsKotlinVectors holds the Go vault to what the phone wrote: every
// vault in vectors/kotlin opens under its password, every file the phone
// recorded reads back to its SHA-256, every account's manifest.sand opens
// with the password alone and lists the same files, and what the phone did
// not change (the settings section, the files and folders it did not touch)
// is exactly as it was.
func TestReadsKotlinVectors(t *testing.T) {
	root := kotlinVectorDir(t)
	cases, err := os.ReadDir(root)
	if os.IsNotExist(err) {
		t.Skip("no Kotlin vectors yet: run the phone app's :core:test with -Psand.writeVectors")
	}
	if err != nil {
		t.Fatal(err)
	}
	found := 0
	for _, c := range cases {
		if !c.IsDir() {
			continue
		}
		found++
		t.Run(c.Name(), func(t *testing.T) { readKotlinVault(t, filepath.Join(root, c.Name())) })
	}
	if found == 0 {
		t.Fatal("the Kotlin vector directory holds no vaults")
	}
}

func readKotlinVault(t *testing.T, dir string) {
	raw, err := os.ReadFile(filepath.Join(dir, "expect.json"))
	if err != nil {
		t.Fatal(err)
	}
	var expect vectorExpect
	if err := json.Unmarshal(raw, &expect); err != nil {
		t.Fatal(err)
	}

	work := t.TempDir()
	if err := copyTree(filepath.Join(dir, "vault"), work, func(string) bool { return true }); err != nil {
		t.Fatal(err)
	}
	t.Chdir(work)

	v, err := Open(filepath.Join(work, "vault.sand"))
	if err != nil {
		t.Fatal(err)
	}
	v.SetInstance(expect.Instance)
	if err := v.Unlock(vectorPasswordOr(expect.Password)); err != nil {
		t.Fatalf("unlocking the vault the phone wrote: %v", err)
	}
	t.Cleanup(v.AwaitReadHistory)
	t.Cleanup(v.AwaitBackupSync)
	t.Cleanup(v.Lock)

	ctx := context.Background()
	for _, f := range expect.Files {
		e, err := v.EntryByPath(MainScope, f.Path)
		if err != nil {
			t.Fatalf("%s: %v", f.Path, err)
		}
		if e.Size != f.Size || e.Hash != f.SHA256 || e.Scheme().String() != f.Scheme {
			t.Fatalf("%s: index says %d bytes, %s, %s; expected %d, %s, %s",
				f.Path, e.Size, e.Hash, e.Scheme(), f.Size, f.SHA256, f.Scheme)
		}
		r, _, err := v.OpenSequential(ctx, e.ID)
		if err != nil {
			t.Fatalf("%s: %v", f.Path, err)
		}
		data, err := io.ReadAll(r)
		if c, ok := r.(io.Closer); ok {
			c.Close()
		}
		if err != nil {
			t.Fatalf("reading %s: %v", f.Path, err)
		}
		sum := sha256.Sum256(data)
		if hexs(sum[:]) != f.SHA256 {
			t.Fatalf("%s rebuilt to different bytes", f.Path)
		}
	}
	for _, p := range expect.Absent {
		if _, err := v.EntryByPath(MainScope, p); err == nil {
			t.Fatalf("%s should be gone", p)
		}
	}
	for _, d := range expect.Folders {
		if !v.FolderExists(MainScope, d) {
			t.Fatalf("folder %s is missing", d)
		}
	}
	if expect.MovieKey != "" && v.MovieAPIKey() != expect.MovieKey {
		t.Fatalf("the sealed settings section did not survive the phone: film key %q", v.MovieAPIKey())
	}

	v.mu.RLock()
	phone := v.manifest.Instances[expect.Instance]
	clock := v.manifest.Clock[expect.Instance]
	tombstoned := len(v.manifest.Tombstones)
	v.mu.RUnlock()
	if phone == nil || !phone.Phone || clock == 0 {
		t.Fatalf("the phone did not sign its writes: register %+v, clock %d", phone, clock)
	}
	if len(expect.Absent) > 0 && tombstoned == 0 {
		t.Fatal("a delete on the phone left no tombstone")
	}

	// Every account's copy of the index opens with the password alone.
	accounts, err := v.Providers()
	if err != nil {
		t.Fatal(err)
	}
	for _, cfg := range accounts {
		data, err := os.ReadFile(filepath.Join(cfg.Option("path"), BackupKey))
		if err != nil {
			t.Fatalf("%s holds no manifest.sand: %v", cfg.Name, err)
		}
		snap, err := OpenBackup(data, vectorPasswordOr(expect.Password))
		if err != nil {
			t.Fatalf("%s's manifest.sand: %v", cfg.Name, err)
		}
		var paths []string
		for _, e := range snap.Manifest.Entries {
			paths = append(paths, e.Path())
		}
		sort.Strings(paths)
		var want []string
		for _, f := range expect.Files {
			want = append(want, f.Path)
		}
		sort.Strings(want)
		if strings.Join(paths, "\n") != strings.Join(want, "\n") {
			t.Fatalf("%s's manifest.sand lists %v, expected %v", cfg.Name, paths, want)
		}
	}
}

func vectorPasswordOr(p string) string {
	if p == "" {
		return vectorPassword
	}
	return p
}
