package vault

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"path/filepath"
	"sort"
	"strings"
	"testing"
	"time"
)

// Bringing an archive from a machine and unpacking it instead of storing it.
//
// The unpacking is Extract's, and the same one a browser upload gets; what is
// particular to an import is that the archive is fetched first, that only
// the archives of a selection are treated this way, and that running the
// same import again has to finish the job rather than repeat it.

func zipBytes(t *testing.T, files map[string]string) string {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for _, name := range sortedNames(files) {
		w, err := zw.CreateHeader(&zip.FileHeader{
			Name: name, Method: zip.Deflate,
			Modified: time.Date(2019, 6, 1, 12, 0, 0, 0, time.UTC),
		})
		if err != nil {
			t.Fatal(err)
		}
		w.Write([]byte(files[name]))
	}
	zw.Close()
	return buf.String()
}

func tarGzBytes(t *testing.T, files map[string]string) string {
	t.Helper()
	var buf bytes.Buffer
	gz := gzip.NewWriter(&buf)
	tw := tar.NewWriter(gz)
	for _, name := range sortedNames(files) {
		if err := tw.WriteHeader(&tar.Header{Name: name, Mode: 0o644, Size: int64(len(files[name])), Typeflag: tar.TypeReg}); err != nil {
			t.Fatal(err)
		}
		tw.Write([]byte(files[name]))
	}
	tw.Close()
	gz.Close()
	return buf.String()
}

func sortedNames(m map[string]string) []string {
	names := make([]string, 0, len(m))
	for name := range m {
		names = append(names, name)
	}
	sort.Strings(names)
	return names
}

func TestImportExtractsAnArchiveIntoAFolderNamedAfterIt(t *testing.T) {
	builders := map[string]func(*testing.T, map[string]string) string{
		"takeout-001.zip":    zipBytes,
		"takeout-001.tar.gz": tarGzBytes,
	}
	for name, build := range builders {
		t.Run(name, func(t *testing.T) {
			v, id, root := importFixture(t)
			seed(t, filepath.Join(root, "exports", name), build(t, map[string]string{
				"Takeout/Photos/a.jpg":      "pixels",
				"Takeout/Photos/trip/b.jpg": "more pixels",
			}))

			summary, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
				Paths: []string{"exports/" + name}, Dest: "/inbox", Extract: true,
			})
			if err != nil {
				t.Fatalf("import: %v", err)
			}
			if summary.Extracted != 1 || summary.ExtractedFiles != 2 || summary.Imported != 0 || summary.Failed != 0 {
				t.Fatalf("summary: %+v", summary)
			}
			// A file chosen by itself lands in Dest, so its folder does too.
			if got := read(t, v, "/inbox/takeout-001/Takeout/Photos/trip/b.jpg"); got != "more pixels" {
				t.Errorf("stored %q", got)
			}
			if v.manifest.ByPath("/inbox/"+name) != nil {
				t.Error("the archive itself was stored")
			}
			// An archive that simply unpacked is a count, not a line.
			if len(summary.Results) != 0 {
				t.Errorf("a clean extraction listed lines: %+v", summary.Results)
			}
		})
	}
}

func TestImportExtractKeepsTheTimesTheArchiveRecorded(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "old.zip"), zipBytes(t, map[string]string{"photo.txt": "x"}))

	if _, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
		Paths: []string{"old.zip"}, Dest: "/", Extract: true,
	}); err != nil {
		t.Fatal(err)
	}
	if got := v.manifest.ByPath("/old/photo.txt").ModifiedAt; got.Year() != 2019 {
		t.Errorf("modified = %v, want the 2019 the archive recorded, not the archive's own time", got)
	}
}

// Only the archives of a selection are unpacked; everything else arrives as
// it always did, and where a folder put it.
func TestImportExtractLeavesOtherFilesAlone(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "drive", "notes.txt"), "plain")
	seed(t, filepath.Join(root, "drive", "old", "album.zip"), zipBytes(t, map[string]string{"one.txt": "1"}))

	summary, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
		Paths: []string{"drive"}, Dest: "/", Extract: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if summary.Imported != 1 || summary.Extracted != 1 || summary.ExtractedFiles != 1 {
		t.Fatalf("summary: %+v", summary)
	}
	want := []string{"/drive/notes.txt", "/drive/old/album/one.txt"}
	if got := stored(v, want...); strings.Join(got, ",") != strings.Join(want, ",") {
		t.Errorf("landed at %v, want %v", got, want)
	}
}

// Without the option an archive is a file like any other.
func TestImportStoresAnArchiveAsItIsUnlessAsked(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "album.zip"), zipBytes(t, map[string]string{"one.txt": "1"}))

	summary, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
		Paths: []string{"album.zip"}, Dest: "/",
	})
	if err != nil || summary.Imported != 1 || summary.Extracted != 0 {
		t.Fatalf("summary: %+v, err %v", summary, err)
	}
	if v.manifest.ByPath("/album.zip") == nil || v.manifest.ByPath("/album/one.txt") != nil {
		t.Error("the archive was unpacked without being asked")
	}
}

// Re-running is how an import resumes. An archive is fetched again, since
// nothing here says it ever was, but what is already in its folder is left
// alone rather than stored a second time beside itself.
func TestImportExtractRunAgainStoresOnlyWhatIsMissing(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "album.zip"), zipBytes(t, map[string]string{"one.txt": "1", "two.txt": "22"}))
	req := ImportRequest{Paths: []string{"album.zip"}, Dest: "/", Extract: true}

	if _, err := v.ImportFromSource(context.Background(), MainScope, id, req); err != nil {
		t.Fatal(err)
	}
	// As a first run that was stopped part-way would have left it.
	if _, err := v.Delete(context.Background(), v.manifest.ByPath("/album/two.txt").ID); err != nil {
		t.Fatalf("delete: %v", err)
	}

	summary, err := v.ImportFromSource(context.Background(), MainScope, id, req)
	if err != nil {
		t.Fatal(err)
	}
	if summary.Extracted != 1 || summary.ExtractedFiles != 1 {
		t.Errorf("summary: %+v, want only the missing file stored", summary)
	}
	listing, _ := v.List(MainScope, "/album")
	if len(listing.Files) != 2 {
		t.Errorf("/album holds %d files, want the two and no copies", len(listing.Files))
	}

	// Overwrite is how somebody says "all of it again anyway".
	req.Overwrite = true
	summary, _ = v.ImportFromSource(context.Background(), MainScope, id, req)
	if summary.ExtractedFiles != 2 {
		t.Errorf("with overwrite: %+v, want both stored again", summary)
	}
	if listing, _ := v.List(MainScope, "/album"); len(listing.Files) != 2 {
		t.Errorf("/album holds %d files after overwriting", len(listing.Files))
	}
}

func TestImportExtractReportsWhatAnArchiveCouldNotGiveUp(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "evil.zip"), zipBytes(t, map[string]string{
		"../escaped.txt": "out",
		"fine.txt":       "in",
	}))
	seed(t, filepath.Join(root, "fake.zip"), "not an archive at all")

	summary, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
		Paths: []string{"evil.zip", "fake.zip"}, Dest: "/inbox", Extract: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if summary.Extracted != 1 || summary.ExtractedFiles != 1 || summary.Failed != 1 {
		t.Fatalf("summary: %+v", summary)
	}
	if len(summary.Results) != 2 {
		t.Fatalf("results: %+v, want a line for each", summary.Results)
	}
	evil, fake := summary.Results[0], summary.Results[1]
	if !evil.OK || evil.Dest != "/inbox/evil" || len(evil.Warnings) != 1 || !strings.Contains(evil.Warnings[0], "escaped.txt") {
		t.Errorf("evil.zip: %+v, want it unpacked with the refused entry named", evil)
	}
	if fake.OK || !strings.Contains(fake.Error, "not a readable zip") {
		t.Errorf("fake.zip: %+v", fake)
	}
	if v.manifest.ByPath("/escaped.txt") != nil || v.manifest.ByPath("/inbox/escaped.txt") != nil {
		t.Error("an entry climbed out of its archive's folder")
	}
}

// An archive is held whole on this machine to be read, so the machine's
// ceiling on that applies — and says which setting it is.
func TestImportExtractRefusesAnArchiveTooLargeToHold(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "big.zip"), zipBytes(t, map[string]string{"a.txt": strings.Repeat("x", 4096)}))
	tune := v.Tuning()
	tune.UploadLimit = 10
	v.SetTuning(tune)

	summary, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
		Paths: []string{"big.zip"}, Dest: "/", Extract: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if summary.Failed != 1 || !strings.Contains(summary.Results[0].Error, "Largest upload") {
		t.Errorf("summary: %+v", summary)
	}
	if left, _ := filepath.Glob(filepath.Join(filepath.Dir(v.Path()), ".sand-upload-*")); len(left) != 0 {
		t.Errorf("left behind: %v", left)
	}
}

func TestImportExtractReportsBothHalvesAndLeavesNoSpool(t *testing.T) {
	v, id, root := importFixture(t)
	seed(t, filepath.Join(root, "album.zip"), zipBytes(t, map[string]string{"one.txt": "1"}))

	stages := map[TransferStage]bool{}
	var last TransferProgress
	_, err := v.ImportFromSource(context.Background(), MainScope, id, ImportRequest{
		Paths: []string{"album.zip"}, Dest: "/", Extract: true,
		OnProgress: func(at TransferProgress) { stages[at.Stage] = true; last = at },
	})
	if err != nil {
		t.Fatal(err)
	}
	if !stages[StageFetching] || !stages[StageExtracting] {
		t.Errorf("stages seen: %v, want the fetch and the extraction", stages)
	}
	if last.Stage != StageExtracting || last.Done != last.Size {
		t.Errorf("last report: %+v, want the archive read to its end", last)
	}
	if left, _ := filepath.Glob(filepath.Join(filepath.Dir(v.Path()), ".sand-upload-*")); len(left) != 0 {
		t.Errorf("left behind: %v", left)
	}
}

func TestRelSegments(t *testing.T) {
	good := map[string]string{
		"":                  "",
		"a.txt":             "a.txt",
		"a/b/c.txt":         "a/b/c.txt",
		`win\style\c.txt`:   "win/style/c.txt",
		"./a//b/./c.txt":    "a/b/c.txt",
		"trailing/slashes/": "trailing/slashes",
	}
	for in, want := range good {
		got, err := RelSegments(in)
		if err != nil || strings.Join(got, "/") != want {
			t.Errorf("RelSegments(%q) = %v, %v; want %q", in, got, err, want)
		}
	}
	for _, bad := range []string{"../a", "a/../b", "/etc/passwd", `..\a`, "a/.."} {
		if got, err := RelSegments(bad); err == nil {
			t.Errorf("RelSegments(%q) = %v, want it refused", bad, got)
		}
	}
}

func TestExtractInto(t *testing.T) {
	if got, err := ExtractInto("/inbox/", "Trip 2024.tar.gz"); err != nil || got != "/inbox/Trip 2024" {
		t.Errorf("got %q, %v", got, err)
	}
	if got, err := ExtractInto("/", "a.zip"); err != nil || got != "/a" {
		t.Errorf("got %q, %v", got, err)
	}
	if _, err := ExtractInto("/", "notes.txt"); err != ErrNotAnArchive {
		t.Errorf("err = %v, want ErrNotAnArchive", err)
	}
}
