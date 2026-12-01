package vault

import (
	"context"
	"errors"
	"fmt"
	"io"
	"path"
	"strings"
	"sync/atomic"
	"time"

	"github.com/chinmay28/SandHarbor/internal/tuning"
	// Named apart from the package: this one's tests have an unpack of their own.
	archives "github.com/chinmay28/SandHarbor/internal/unpack"
)

// Unpacking an archive into a folder of the vault instead of storing it.
//
// An archive — a zip, or a gzipped tar — becomes a folder beside where it
// would itself have landed, named after it: photos.zip in /inbox is
// /inbox/photos, holding what the archive held. The archive is never stored.
// Reading it is internal/unpack, which hands each entry over and vouches for
// none of them; everything it hands over goes through the door a file dropped
// in a folder goes through — the same check of its path, the same scatter —
// because an archive's paths are its author's word about a tree, and that
// word is not believed.
//
// It is here rather than with either of its callers because there are two: a
// browser that uploaded the archive, and an import that fetched it off
// another machine. Where the archive came from is theirs; what becomes of it
// is the same.

// maxExtractNotes is how many lines of each kind an ExtractReport keeps
// before it only counts: an archive of twenty thousand entries that all fail
// the same way is one reason said twenty thousand times.
const maxExtractNotes = 10

// extractProgressEvery is how often an extraction says where it has got to.
const extractProgressEvery = 500 * time.Millisecond

// ExtractProgress is where an extraction has got to.
type ExtractProgress struct {
	// Files is how many files have been stored so far.
	Files int `json:"files"`
	// Done and Total are bytes of the archive itself, read and in all: the
	// one measure both a zip and a tar have before they have been walked.
	Done  int64 `json:"done"`
	Total int64 `json:"total"`
	// Current is the entry being stored, as the archive names it.
	Current string `json:"current,omitempty"`
}

// ExtractReport is what unpacking an archive came to.
type ExtractReport struct {
	// Extracted counts the files stored.
	Extracted int `json:"extracted"`

	// Present counts the files left alone because the folder already held
	// them at the same path and size — what a second run over the same
	// archive finds, and what makes that second run a resumption rather than
	// a second copy of everything.
	Present int `json:"present,omitempty"`

	// Failed counts the entries that could not be stored, and Failures says
	// why of the first few, a line each: the entry's path and its reason.
	Failed   int      `json:"failed"`
	Failures []string `json:"failures,omitempty"`

	// Skipped counts what was left out for not being a file — a link, a
	// device, a password-protected entry — and Skips names the first few.
	Skipped int      `json:"skipped"`
	Skips   []string `json:"skips,omitempty"`

	// Warnings is what storing the files had to say, the first few of them.
	Warnings []string `json:"warnings,omitempty"`
}

func extractNote(list *[]string, line string) {
	if len(*list) < maxExtractNotes {
		*list = append(*list, line)
	}
}

// ExtractOptions is how an archive's files are stored.
type ExtractOptions struct {
	// Overwrite, Accounts and Scheme are an upload's own choices, applied to
	// every file in the archive. Overwrite also stores a file the folder
	// already holds rather than leaving it.
	Upload UploadOptions

	// Limits bounds what the archive may unpack to. The zero value is the
	// machine's own settings (tuning.Tuning: ExtractLimit, ExtractEntries).
	Limits archives.Limits

	// OnProgress, when set, is called as the extraction goes — from more
	// than one goroutine, though never from two at once — and must not block.
	OnProgress func(ExtractProgress)
}

// ErrNotAnArchive is what ExtractInto answers for a name it cannot unpack.
var ErrNotAnArchive = errors.New("only a .zip, .tar.gz or .tgz archive can be extracted")

// IsArchive reports whether a file of this name is one Extract can unpack.
func IsArchive(name string) bool {
	_, ok := archives.FormatOf(name)
	return ok
}

// ExtractInto says which folder an archive called name, lying in dir, unpacks
// into: dir's own folder named for the archive without its extension. It
// fails with ErrNotAnArchive for a name that is not an archive, and for one
// whose folder would not be a name the vault accepts.
func ExtractInto(dir, name string) (string, error) {
	if !IsArchive(name) {
		return "", ErrNotAnArchive
	}
	stem, err := SanitizeName(archives.FolderName(name))
	if err != nil {
		return "", err
	}
	return JoinPath(CleanDir(dir), stem), nil
}

// RelSegments splits a relative path nobody has vouched for — a browser's
// word about a dropped folder, an archive's about its contents — into names
// safe to build folders from. Separators are normalised because Windows and
// Unix do not agree on them, "." segments are dropped as the nothing they
// are, and anything else that is not a plain name is an error rather than
// something to be quietly repaired: a rooted path and a ".." are refused, not
// cleaned away, since a path asking to climb out of the folder it was sent to
// is not one to guess the intent of.
func RelSegments(rel string) ([]string, error) {
	rel = strings.TrimSpace(strings.ReplaceAll(rel, "\\", "/"))
	if rel == "" {
		return nil, nil
	}
	if strings.HasPrefix(rel, "/") {
		return nil, fmt.Errorf("invalid path %q", rel)
	}

	var segments []string
	for _, segment := range strings.Split(rel, "/") {
		switch strings.TrimSpace(segment) {
		case "", ".":
			continue
		case "..":
			return nil, fmt.Errorf("invalid path %q", rel)
		}
		name, err := SanitizeName(segment)
		if err != nil {
			return nil, err
		}
		segments = append(segments, name)
	}
	return segments, nil
}

// Extract unpacks the archive in src — size bytes long, and called name —
// into the folder ExtractInto(dir, name) names, and reports what happened.
//
// The report is never nil, and stands beside an error as what was managed
// before it: an archive cut short has still given up the files before the
// cut, and those stay stored. An entry that cannot be stored is a line in the
// report and the rest carry on; the error is for what stopped the archive
// itself — it is not one, it is over a limit, or ctx ended.
//
// A file the folder already holds at the same path and size is left alone
// (unless Upload.Overwrite), so running the same archive again finishes what
// the first run did not rather than storing everything twice.
//
// Folders are made as entries need them rather than up front, so an archive
// refused whole leaves nothing behind. A top folder in the archive with the
// archive's own name is not nested a second time: project-1.0.tar.gz holding
// project-1.0/ is that folder, not a folder holding it.
func (v *Vault) Extract(ctx context.Context, scope Scope, dir, name string, src io.ReaderAt, size int64, opts ExtractOptions) (*ExtractReport, error) {
	report := &ExtractReport{}
	root, err := ExtractInto(dir, name)
	if err != nil {
		return report, err
	}
	format, _ := archives.FormatOf(name)
	stem := path.Base(root)

	limits := opts.Limits
	if limits == (archives.Limits{}) {
		t := v.Tuning()
		limits = archives.Limits{MaxEntries: t.ExtractEntries, MaxBytes: t.ExtractLimit}
	}

	// Said on a clock rather than as each entry ends: a film inside an
	// archive is minutes with no entry ending, and whoever is watching should
	// still see it move and which file it is on. The walk and the clock are
	// two goroutines, so what the clock reads is kept apart from the report.
	counted := &countingReaderAt{r: src}
	var (
		files   atomic.Int64
		current atomic.Value
	)
	current.Store("")
	tell := func() {
		if opts.OnProgress != nil {
			opts.OnProgress(ExtractProgress{
				Files: int(files.Load()), Done: min(counted.n.Load(), size), Total: size,
				Current: current.Load().(string),
			})
		}
	}
	tell()
	stop := tick(extractProgressEvery, tell)

	made := map[string]bool{}
	refuse := func(entry string, err error) {
		report.Failed++
		extractNote(&report.Failures, entry+": "+err.Error())
	}

	skipped, err := archives.Walk(format, counted, size, limits, func(entry archives.Entry, body io.Reader) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		segments, err := RelSegments(entry.Path)
		if err != nil {
			refuse(entry.Path, err)
			return nil
		}
		if len(segments) > 0 && segments[0] == stem && (entry.Dir || len(segments) > 1) {
			segments = segments[1:]
		}

		folders := segments
		if !entry.Dir && len(segments) > 0 {
			folders = segments[:len(segments)-1]
		}
		into := root
		for _, segment := range folders {
			into = JoinPath(into, segment)
		}
		if err := v.ensureFolder(scope, into, made); err != nil {
			refuse(entry.Path, err)
			return nil
		}
		if entry.Dir || len(segments) == 0 {
			return nil
		}
		leaf := segments[len(segments)-1]

		if !opts.Upload.Overwrite && v.holds(scope, JoinPath(into, leaf), entry.Size) {
			report.Present++
			return nil
		}

		current.Store(entry.Path)
		upload := opts.Upload
		upload.ModifiedAt, upload.OnScattered = entry.ModTime, nil
		_, warnings, err := v.UploadStream(ctx, scope, into, leaf, body, upload)
		for _, w := range warnings {
			extractNote(&report.Warnings, entry.Path+": "+w)
		}
		if err != nil {
			// Stopped, not failed: the file in hand is not a casualty to
			// list, and nothing after it can store either.
			if ctx.Err() != nil {
				return ctx.Err()
			}
			refuse(entry.Path, err)
			return nil
		}
		report.Extracted++
		files.Add(1)
		return nil
	})
	stop()
	current.Store("")
	tell()

	for _, skip := range skipped {
		report.Skipped++
		extractNote(&report.Skips, fmt.Sprintf("%s (%s)", skip.Path, skip.Reason))
	}

	switch {
	case errors.Is(err, archives.ErrTooLarge):
		err = fmt.Errorf("it unpacks to more than the %s this machine is set to extract from one archive — raise \"Largest extraction\" in the machine settings, or extract it yourself and bring the folder",
			tuning.FormatBytes(limits.MaxBytes))
	case errors.Is(err, archives.ErrTooManyEntries):
		err = fmt.Errorf("it holds more than the %d entries this machine is set to take from one archive — raise \"Entries per archive\" in the machine settings, or extract it yourself and bring the folder a part at a time",
			limits.MaxEntries)
	}
	return report, err
}

// holds reports whether the vault already has a file at full of this size.
func (v *Vault) holds(scope Scope, full string, size int64) bool {
	v.mu.RLock()
	defer v.mu.RUnlock()

	m, err := v.manifestForLocked(scope)
	if err != nil {
		return false
	}
	entry := m.ByPath(full)
	return entry != nil && entry.Size == size
}

// countingReaderAt counts what is read through it, for progress that measures
// an archive by how much of it has been read.
type countingReaderAt struct {
	r io.ReaderAt
	n atomic.Int64
}

func (c *countingReaderAt) ReadAt(p []byte, off int64) (int, error) {
	n, err := c.r.ReadAt(p, off)
	c.n.Add(int64(n))
	return n, err
}

// tick calls fn at an interval until the function it returns is called, which
// waits for a call in flight to finish.
func tick(interval time.Duration, fn func()) (stop func()) {
	done := make(chan struct{})
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		ticker := time.NewTicker(interval)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				fn()
			case <-done:
				return
			}
		}
	}()
	return func() {
		close(done)
		<-stopped
	}
}
