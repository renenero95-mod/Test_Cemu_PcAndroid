# Xbox disc image inspection (XDVDFS, read-only)

`core/xiso/Xiso.kt` reads the file-system **metadata** of an Xbox disc image already stored in the library: the volume descriptor
(sector 32 of the game partition, `MICROSOFT*XBOX*MEDIA` at both ends) and the directory trees (binary search trees of
`left,right,sector,size,attributes,nameLength,name` entries, 2048-byte sectors). Partition offsets tried: `0`, `0x0FD90000`,
`0x89D80000`, `0x02080000`.

What it does: counts files/folders, lists `.xex` files, and can stream one named file out of the image as a **plain byte copy** into the
library ("Extract" in the Library tab), where it is then classified (XEX1/XEX2/unknown) and statically analysed like any other source.

**Direct open (no copy):** `ByteSource` (`FileByteSource`, `ChannelByteSource`, `ByteArraySource`) gives positional random reads, so the app can open
a disc image straight from the Storage Access Framework (`FileChannel` on the file descriptor, no import) - "Open disc image (no copy)..." in the Library tab.
A 7.8 GB image is therefore inspected without doubling storage; "Extract" copies only the chosen file into the library.

What it does not do: decrypt, descramble, decompress, patch, or execute anything. Whatever protection an executable carries is untouched, and
converting such an executable is out of scope unless its payload is usable as-is (see PROJECT_PROGRESS.md, "Boundaries").

Safety bounds: every read is checked against the image length; directories <= 4 MiB; <= 20 000 directories; <= 300 000 entries; depth <= 32;
cycles and out-of-range pointers are rejected (`Malformed`), names are reduced to printable ASCII without path separators.

Validation status: tested against synthetic images produced by the test suite's own writer of the documented layout. **Not yet validated on a
real disc image** - if the Library tab says "Not an Xbox disc image" or "structure problem" for a real ISO, that is a finding to report.
