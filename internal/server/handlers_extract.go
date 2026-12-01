package server

import (
	"context"
	"fmt"
	"io"
	"log"
	"net/http"
	"time"

	"github.com/chinmay28/SandHarbor/internal/unpack"
	"github.com/chinmay28/SandHarbor/internal/vault"
)

// Unpacking an uploaded archive into a folder instead of storing it as it is.
//
// An upload names the files it wants treated this way ("extract-N"), and each
// one becomes a folder beside where the archive itself would have landed,
// named after it: photos.zip posted to /inbox is /inbox/photos, holding what
// the archive held. The archive is never stored. Everything in it goes through
// the same door a file dropped in a folder goes through — the same path check,
// the same scatter — because an archive's paths are its author's word about a
// tree, exactly as a form's "rel-N" is the browser's, and neither is believed.
//
// The request only brings the archive here. Unpacking it is a run of its own
// (extract_runs.go) that carries on whether or not the page that uploaded it
// is still open, so the request is answered as soon as the archive is safely
// on this machine's disk and the run has a place in the queue.

// maxNamedSkips is how many passed-over entries an answer names before it
// starts counting them instead.
const maxNamedSkips = 10

// formExtract reports whether the nth file of an upload was sent to be
// unpacked rather than stored. Named for the file's position, like every other
// per-file field.
func formExtract(r *http.Request, index int) bool {
	values := r.MultipartForm.Value[fmt.Sprintf("extract-%d", index)]
	return len(values) > 0 && (values[0] == "1" || values[0] == "true")
}

// extractLimits is how much one archive may unpack to on this server: what
// the machine's settings say (internal/tuning — a Pi and a workstation are
// not given the same), unless the Server was built with a ceiling of its own.
// The cap is on the other side of the compression, so a few megabytes of
// zeros cannot ask for a terabyte of somebody's clouds; the entry count is a
// cap on memory, since a zip's directory is read whole before its first file.
func (s *Server) extractLimits(v *vault.Vault) unpack.Limits {
	t := v.Tuning()
	limits := unpack.Limits{MaxEntries: t.ExtractEntries, MaxBytes: t.ExtractLimit}
	if s.MaxExtractSize > 0 {
		limits.MaxBytes = s.MaxExtractSize
	}
	return limits
}

// extractor is one archive's unpacking, settled when it was asked for: where
// it goes and how its files are stored. The unpacking itself is the vault's
// (vault.Extract), which an import from another machine uses as well.
type extractor struct {
	v     *vault.Vault
	scope vault.Scope
	// dir is the folder the archive would itself have landed in, name its
	// own name, and root the folder it unpacks into.
	dir, name, root string
	opts            vault.UploadOptions
	limits          unpack.Limits
}

// planExtract settles, before anything is kept, what unpacking the archive
// uploaded as place would mean. An archive that cannot be unpacked at all is
// refused here, while the request that brought it is still there to be told.
func (s *Server) planExtract(v *vault.Vault, scope vault.Scope, place uploadPlace, opts vault.UploadOptions) (extractor, error) {
	root, err := vault.ExtractInto(place.Dir, place.Name)
	if err != nil {
		return extractor{}, err
	}
	// The archive's own time is not its contents': each entry has one.
	opts.ModifiedAt = time.Time{}
	return extractor{
		v: v, scope: scope, dir: place.Dir, name: place.Name, root: root,
		opts: opts, limits: s.extractLimits(v),
	}, nil
}

// queueExtract takes an uploaded archive off the request that brought it and
// queues it to be unpacked. The archive is copied beside the vault first: the
// multipart parser's own copy is gone the moment the request ends, and the
// run will only be starting then.
func (s *Server) queueExtract(v *vault.Vault, x extractor, label string, src io.Reader, size int64) (extractRun, error) {
	spool, discard, err := v.NewSpool()
	if err != nil {
		return extractRun{}, err
	}
	if _, err := io.Copy(spool, src); err != nil {
		discard()
		return extractRun{}, fmt.Errorf("could not keep the archive to extract it: %w", err)
	}
	return s.queueExtractOf(x, label, spool, size, discard)
}

// queueExtractOf queues an archive that is already in a file of its own, and
// takes that file over: discard is called when the run is done with it, or at
// once if the run is refused. An archive that arrived in pieces is already
// beside the vault, so it comes straight here.
func (s *Server) queueExtractOf(x extractor, label string, spool io.ReaderAt, size int64, discard func()) (extractRun, error) {
	run := extractRun{Name: label, Dir: x.root, Vault: string(x.scope), At: extractProgress{Total: size}}
	return s.extracts.add(run, func(ctx context.Context, onProgress func(extractProgress)) (*extractReport, error) {
		report, err := x.v.Extract(ctx, x.scope, x.dir, x.name, spool, size, vault.ExtractOptions{
			Upload: x.opts, Limits: x.limits, OnProgress: onProgress,
		})
		log.Printf("extracted %s into %s: %d stored, %d already there, %d failed, %d left out",
			label, x.root, report.Extracted, report.Present, report.Failed, report.Skipped)
		return report, err
	}, discard)
}

// handleExtractRuns lists the archives waiting, being unpacked and lately
// finished.
func (s *Server) handleExtractRuns(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"runs": s.extracts.all()})
}

// handleExtractStop cancels a waiting or running extraction, or forgets a
// finished one's result. What it had stored stays stored.
func (s *Server) handleExtractStop(w http.ResponseWriter, r *http.Request) {
	if !s.extracts.stop(r.PathValue("run")) {
		writeError(w, http.StatusNotFound, "no extraction by that name is running", "NOT_FOUND")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"runs": s.extracts.all()})
}
