/* What was chosen to be uploaded, before any of it is sent.
 *
 * A browser will not hand over a folder. Both ways of choosing one — the
 * picker with `webkitdirectory` set, and dropping it on the window — hand over
 * the files inside it instead, and it is up to us to keep the shape they came
 * in. So a choice is not a list of files here but a list of files each with the
 * path it had inside whatever was chosen, plus the folders themselves, because
 * a folder holding nothing has no file to carry it and would otherwise be the
 * one part of a dropped tree that did not arrive.
 *
 * A file picked on its own is the same thing with a path that is just its name,
 * which is why nothing downstream needs to know which of the two it was.
 */

/* A ceiling on how much one choice can be. Not a policy about what is worth
   uploading — a guard on the walk, so a folder pointed at a home directory
   fails saying so rather than filling memory while nothing appears to happen. */
export const MAX_FILES = 20000

export class TooManyFiles extends Error {
  constructor(limit) {
    super(`That folder holds more than ${limit.toLocaleString()} files — upload it a part at a time.`)
    this.name = 'TooManyFiles'
  }
}

/* From the file picker. `webkitRelativePath` is set on every file when the
   input asked for a directory and empty when it asked for files, so the two
   cases are the same code. Empty folders never reach us here: the picker only
   reports files, which is a browser limit and not one worth pretending away. */
export function picksFromInput(fileList) {
  const files = Array.from(fileList || []).map((file) => ({
    file,
    path: file.webkitRelativePath || file.name,
  }))
  return { files, dirs: [] }
}

/* From a drop. Anything dropped may be a folder, and only the entries API can
   say so or look inside one.
 *
 * The entries have to be taken out of the DataTransfer synchronously — the list
 * is emptied when the drop event finishes, so grabbing them after the first
 * await gets nothing. That is why this reads the items first and only then
 * starts walking.
 */
export async function picksFromDrop(dataTransfer) {
  const items = Array.from(dataTransfer?.items || [])
  const entries = items
    .filter((item) => item.kind === 'file')
    .map((item) => (item.webkitGetAsEntry ? item.webkitGetAsEntry() : null))
    .filter(Boolean)
  // Taken now for the same reason, so the fallback below still has something
  // to fall back to.
  const dropped = Array.from(dataTransfer?.files || [])

  // A browser without the entries API, or a drag that carried no real entry:
  // whatever files came through, as files. Folders are silently absent there,
  // which is what dropping a folder has always done.
  if (!entries.length) return picksFromInput(dropped)

  const out = { files: [], dirs: [] }
  for (const entry of entries) await walk(entry, '', out)
  return out
}

async function walk(entry, prefix, out) {
  if (out.files.length > MAX_FILES) throw new TooManyFiles(MAX_FILES)

  if (entry.isFile) {
    const file = await new Promise((resolve, reject) => entry.file(resolve, reject))
    out.files.push({ file, path: prefix + entry.name })
    return
  }
  if (!entry.isDirectory) return

  const dir = prefix + entry.name
  out.dirs.push(dir)
  const reader = entry.createReader()
  /* readEntries hands back a page at a time and signals the end with an empty
     page, so it has to be asked until it gives one — a directory of 300 files
     arrives in chunks of 100 and reading it once would lose two thirds. */
  for (;;) {
    const batch = await new Promise((resolve, reject) => reader.readEntries(resolve, reject))
    if (!batch.length) break
    for (const child of batch) await walk(child, `${dir}/`, out)
  }
}

/* The folders a choice needs that no file would make on its own. Sending every
   folder would be sending most of them twice, since a file's own path already
   names the ones above it. */
export function emptyDirs({ files, dirs }) {
  const held = new Set()
  for (const { path } of files) {
    const parts = path.split('/')
    for (let i = 1; i < parts.length; i++) held.add(parts.slice(0, i).join('/'))
  }
  return dirs.filter((dir) => !held.has(dir))
}

/* How to say what is about to go up. One file is its name; a folder is the
   folder, because "photos and 419 others" is not what was chosen. */
export function describePicks({ files, dirs }) {
  const roots = new Set()
  for (const { path } of files) roots.add(path.includes('/') ? path.split('/')[0] : null)
  for (const dir of dirs) roots.add(dir.split('/')[0])

  const folders = [...roots].filter(Boolean)
  const loose = files.filter(({ path }) => !path.includes('/'))

  if (!folders.length) {
    return loose.length === 1 ? loose[0].file.name : `${loose.length} files`
  }
  const folder = folders.length === 1 ? folders[0] : `${folders.length} folders`
  if (!loose.length) return folder
  return `${folder} and ${loose.length} file${loose.length === 1 ? '' : 's'}`
}

/* The archives the server can unpack into a folder instead of storing as they
   are — the same endings, read the same way, as internal/unpack on the other
   side. Longest first, so "a.tar.gz" loses all of ".tar.gz" and not just the
   ".gz". */
const ARCHIVE_ENDINGS = ['.tar.gz', '.tgz', '.zip']

function archiveEnding(name) {
  const lower = String(name || '').toLowerCase()
  return ARCHIVE_ENDINGS.find((end) => lower.endsWith(end) && lower.length > end.length) || ''
}

export function isArchive(name) {
  return archiveEnding(name) !== ''
}

/* The folder an archive unpacks into: its name without the ending. */
export function archiveFolder(name) {
  const end = archiveEnding(name)
  return end ? name.slice(0, name.length - end.length) : name
}

/* The files of a choice that could be unpacked. */
export function archivePicks({ files }) {
  return files.filter(({ file }) => isArchive(file.name))
}

/* What the box that offers to unpack them says. One archive is named, with
   the folder it would become, because that is the whole of what ticking it
   changes; several are counted. */
export function describeExtract(archives) {
  if (archives.length === 1) {
    const { name } = archives[0].file
    return `Extract ${name} into a folder named ${archiveFolder(name)}, instead of storing the archive. It is unpacked on the machine once uploaded, so the page can be closed`
  }
  return `Extract the ${archives.length} archives, each into a folder named after it, instead of storing them. They are unpacked on the machine once uploaded, so the page can be closed`
}

/* An archive sent to be extracted is unpacked by the machine after its upload
   has been answered (internal/server/extract_runs.go), and the page follows
   it as a run. These say where one has got to and what it came to. */

/* How far through its archive a run is, as a fraction — or null before it
   has anything to measure. The archive's own bytes, read out of in all,
   because that is the one total both a zip and a tar have up front. */
export function extractFraction(run) {
  const at = run?.at || {}
  if (!at.total) return null
  return Math.min(1, (at.done || 0) / at.total)
}

export function extractProgressText(run) {
  if (run?.waiting) return 'waiting for the archive before it'
  const at = run?.at || {}
  const files = at.files || 0
  const count = `${files} file${files === 1 ? '' : 's'} stored`
  return at.current ? `${count} · ${at.current}` : count
}

/* What a finished run came to, in a sentence. Stopped, failed and finished
   all say how much is in the folder, since in every one of them that much
   is. */
export function extractOutcomeText(run) {
  const report = run?.report || {}
  const n = report.extracted || 0
  const files = `${n} file${n === 1 ? '' : 's'}`
  if (run?.cancelled) {
    return n
      ? `Stopped extracting ${run.name}. The ${files} already stored are in ${run.dir}.`
      : `Stopped extracting ${run.name}. Nothing had been stored.`
  }
  if (run?.error) {
    return `Could not extract ${run.name}: ${run.error}`
      + (n ? ` The ${files} stored before that are in ${run.dir}.` : '')
  }
  const failed = report.failed || 0
  // Left alone for being in the folder already, at the same size: what a
  // second run over the same archive finds, and why it stores so little.
  const present = report.present || 0
  return `Extracted ${run?.name} into ${run?.dir} — ${files} stored`
    + (present ? `, ${present} already there` : '')
    + (failed ? `, ${failed} could not be.` : '.')
}

/* The lines under that sentence: why anything was not stored, what was left
   out for not being a file, and what storing had to say. The server keeps the
   first few of each and counts the rest. */
export function extractNotes(run) {
  const report = run?.report || {}
  const lines = [...(report.failures || [])]
  const unnamed = (report.failed || 0) - (report.failures || []).length
  if (unnamed > 0) lines.push(`…and ${unnamed} more that could not be stored.`)
  const skips = report.skips || []
  if (skips.length) {
    const more = (report.skipped || 0) - skips.length
    lines.push(`Left out, not being files: ${skips.join(', ')}${more > 0 ? ` and ${more} more` : ''}.`)
  }
  lines.push(...(report.warnings || []))
  return lines
}

/* How to say what was not sent because the destination already had it. Each
   skipped file matters to whoever chose it, but four hundred of them are a
   wall of text, not a notice — so a few are named and the rest are counted.

   Both halves of the choice are counted, not just the skipped one. "Skipped 7
   files" beside a card uploading 7 reads as one set of seven described two
   ways; "7 of 14, the other 7 are going up" is two sets that plainly add up
   to what was picked, and can be checked against the folder at a glance. */
export function describeSkips(skipped, total) {
  const paths = skipped.map(({ path }) => path)
  if (total === 1) {
    return `Skipped ${paths[0]} — already stored here with the same name and size.`
  }
  if (paths.length === total) {
    return `All ${total} files are already stored here with the same name and size — `
      + 'there is nothing to upload.'
  }
  const named = paths.slice(0, 3).join(', ')
  const more = paths.length - 3
  const left = total - paths.length
  return `Skipped ${paths.length} of ${total} files — already stored here with the same name `
    + `and size: ${named}${more > 0 ? ` and ${more} more` : ''}. `
    + `The other ${left === 1 ? 'file is' : `${left} are`} going up.`
}

/* What was said about the files that were already here but filed under the
   wrong time — corrected in place, since the bytes were never in question. */
export function describeRetimes(retimed) {
  if (retimed === 1) return 'One file was already here with the wrong modified time, now put back to its own.'
  return `${retimed} files were already here with the wrong modified time, now put back to their own.`
}

/* The total, which is the file bytes: a folder costs nothing of its own. */
export function totalBytes({ files }) {
  return files.reduce((sum, { file }) => sum + file.size, 0)
}

/* How much of a choice one request carries.
 *
 * Everything picked used to go up as a single multipart request, which is fine
 * for a file and quietly wrong for a folder: a hundred photos and a gigabyte
 * and a half became one body that had to arrive whole before any of it was
 * stored, spooled to a temp file on the server before a byte of it was looked
 * at, and failed as one thing when it failed at all. Sending it in batches
 * bounds all three — what has arrived is stored and listed while the rest is
 * still going, and what fails takes only its own batch down with it.
 *
 * The byte budget is well under the server's own ceiling on a request
 * (DefaultMaxUploadSize), so a batch is never refused for its size; the file
 * count keeps a batch of small files from being a thousand of them. */
export const BATCH_BYTES = 256 * 1024 * 1024
export const BATCH_FILES = 24

/* Cuts the files of a choice into the requests that will carry them, in the
   order they were chosen so a folder arrives roughly top-down.

   A file bigger than the whole budget still goes — alone, in a batch of its
   own, because splitting a single file across requests is not something this
   endpoint can do and refusing it here would be refusing the one upload most
   worth having. */
export function batchPicks(files, { bytes = BATCH_BYTES, count = BATCH_FILES } = {}) {
  const batches = []
  let batch = []
  let size = 0

  for (const pick of files) {
    const cost = pick.file?.size || 0
    if (batch.length && (batch.length >= count || size + cost > bytes)) {
      batches.push(batch)
      batch = []
      size = 0
    }
    batch.push(pick)
    size += cost
  }
  if (batch.length) batches.push(batch)
  return batches
}

/* Whether a file is too big to ride in a batch and goes up a piece at a time
   instead (POST /api/uploads). A batch is one request, and one request has a
   ceiling on the server — two gigabytes — besides everything between here and
   there that can fail it whole. So anything over the batch budget, which
   would have been a batch of its own anyway, is cut into pieces: no single
   request is large, a piece that fails is sent again alone, and how big the
   file is stops mattering. */
export function goesInPieces(file) {
  return (file?.size || 0) > BATCH_BYTES
}

const PIECE_RETRIES = 4
const pause = (attempt) => new Promise((resolve) => setTimeout(resolve, Math.min(8000, 500 * 2 ** attempt)))

/* Sends a file a piece at a time, in order, and resolves once all of it has
   been taken.

   `send(offset, blob, onPart)` sends one piece and resolves `{ received }`,
   how much of the file the server now has. It rejects with an error carrying
   `received` when the server said where the upload had got to instead — a
   piece whose answer was lost and so was sent twice, or one cut short part
   way — and with `fatal` set when no amount of trying again will help.

   The server's word on where it has got to is always taken over our own, so a
   piece is never skipped and never sent twice into the file. A piece that
   fails is tried again a few times, further apart each time, which is what
   rides out a phone changing networks; the count starts over whenever a piece
   lands. */
export async function sendInPieces(file, pieceSize, send, { retries = PIECE_RETRIES, wait = pause, onProgress } = {}) {
  const size = file.size
  let offset = 0
  let failures = 0

  while (offset < size) {
    const end = Math.min(offset + pieceSize, size)
    const start = offset
    try {
      const { received } = await send(start, file.slice(start, end),
        (fraction) => onProgress?.((start + fraction * (end - start)) / size))
      if (!(received > start)) throw new Error('the server took the piece but did not keep it')
      offset = received
      failures = 0
    } catch (err) {
      if (err.fatal) throw err
      if (typeof err.received === 'number') offset = err.received
      // Being told the piece had in fact landed is progress, not a failure.
      if (offset > start) failures = 0
      else if (++failures > retries) throw err
      else await wait(failures)
    }
    onProgress?.(Math.min(1, offset / size))
  }
}

/* What a batch weighs, for working out how far along a run of them is. */
export function batchBytes(batch) {
  return batch.reduce((sum, { file }) => sum + (file?.size || 0), 0)
}

/* What the error banner says about one file that did not store.

   The server answers a failure with more than its one line: where the upload
   was when it stopped, which clouds turned a part away and why, and what to
   do next. Laid out as one line per thing, indented under the file, because
   the one line — "stored only 1 of 3 shards, need at least 2: shard 2 →
   Drive: 403 …; shard 3 → …" — is all of them run together, and on a phone
   it is unreadable. An older server, or a failure before the vault was
   reached, sends only the line, and the line is what is shown. */
const STAGES = {
  placing: 'nothing was sent',
  reading: 'the file could not be read on the machine running SAND',
  scattering: 'its parts could not all be stored',
  recording: 'its parts were stored but the index could not be written, so they were removed',
}

export function describeFailure(result) {
  const failed = result.failed_parts || []
  const lines = []

  if (failed.length) {
    const parts = result.parts
    const count = parts
      ? ` — ${parts.stored} of ${parts.total} parts landed, ${parts.needed} needed`
      : ''
    lines.push(`${result.name}: ${STAGES[result.stage] || 'upload failed'}${count}`)
    for (const f of failed) {
      lines.push(`  part ${f.part} → ${f.account}${f.kind ? ` (${f.kind})` : ''}: ${f.reason}`)
    }
  } else {
    const where = result.stage && STAGES[result.stage] ? ` (${STAGES[result.stage]})` : ''
    lines.push(`${result.name}: ${result.error || 'upload failed'}${where}`)
  }

  if (result.advice) lines.push(`  ${result.advice}`)
  return lines.join('\n')
}
