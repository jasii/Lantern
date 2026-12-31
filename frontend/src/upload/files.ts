export const is7z = (file: { name: string }) => file.name.toLowerCase().endsWith(".7z");

const readAllEntries = (reader: FileSystemDirectoryReader) =>
  new Promise<FileSystemEntry[]>((resolve, reject) => {
    const all: FileSystemEntry[] = [];
    const next = () =>
      reader.readEntries((batch) => {
        if (!batch.length) return resolve(all);
        all.push(...batch);
        next();
      }, reject);
    next();
  });

async function collect(entry: FileSystemEntry, out: File[], accept: (file: { name: string }) => boolean): Promise<void> {
  if (entry.isFile) {
    if (!accept(entry)) return;
    await new Promise<void>((resolve) =>
      (entry as FileSystemFileEntry).file((file) => (out.push(file), resolve()), () => resolve()),
    );
  } else if (entry.isDirectory) {
    const reader = (entry as FileSystemDirectoryEntry).createReader();
    for (const child of await readAllEntries(reader).catch(() => [])) await collect(child, out, accept);
  }
}

/** Dropped files and folders, searched recursively; `accept` picks the files to keep (card archives by default). Entries must be grabbed synchronously. */
export async function filesFromDrop(data: DataTransfer, accept: (file: { name: string }) => boolean = is7z): Promise<File[]> {
  const items = [...data.items];
  if (!items.length || !("webkitGetAsEntry" in items[0])) return [...data.files].filter(accept);
  const entries = items.map((item) => item.webkitGetAsEntry()).filter((e) => e !== null);
  const out: File[] = [];
  for (const entry of entries) await collect(entry, out, accept);
  return out;
}
