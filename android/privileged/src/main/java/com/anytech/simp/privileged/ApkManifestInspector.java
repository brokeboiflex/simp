package com.anytech.simp.privileged;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Authoritative ZIP Central-Directory APK {@code AndroidManifest.xml} inspector matching Android
 * {@code libziparchive} and {@code apksig} archive resolution rules.
 *
 * <p>Unlike sequential Local-File-Header walkers—which break on AGP {@code zipflinger} padding
 * gaps/virtual entries and can be bypassed by unreferenced decoy LFHs placed ahead of the real
 * Central-Directory-referenced manifest—this inspector locates the authoritative ZIP End of Central
 * Directory ({@code 0x06054b50}), walks every Central Directory record ({@code 0x02014b50}),
 * rejects ambiguous/duplicate/ZIP64 manifest tricks, verifies the target Local File Header
 * ({@code 0x04034b50}) + CRC-32, and parses the binary {@code ResXMLTree} ({@code 0x0003})
 * {@code <manifest>} element before {@code PackageInstaller.Session.commit(...)}.
 */
final class ApkManifestInspector {
    static final long MAX_APK_STREAM_BYTES = 536_870_912L; // 512 MiB
    static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024; // 8 MiB uncompressed AXML cap
    private static final int MAX_CENTRAL_DIR_BYTES = 64 * 1024 * 1024; // 64 MiB Central Directory cap
    private static final int COPY_CHUNK_BYTES = 65_536;

    private static final int ZIP_EOCD_MIN_SIZE = 22;
    private static final int ZIP_MAX_COMMENT_LEN = 0xFFFF;
    private static final int ZIP_MAX_EOCD_SEARCH = ZIP_EOCD_MIN_SIZE + ZIP_MAX_COMMENT_LEN; // 65,557
    private static final int ZIP_CD_HEADER_SIZE = 46;
    private static final int ZIP_LFH_HEADER_SIZE = 30;
    private static final int ZIP64_EOCD_LOCATOR_SIZE = 20;

    private static final long ZIP_LOCAL_FILE_HEADER_SIG = 0x04034b50L;
    private static final long ZIP_CENTRAL_DIR_HEADER_SIG = 0x02014b50L;
    private static final long ZIP_ZIP64_EOCD_LOCATOR_SIG = 0x07064b50L;

    private static final int ZIP_METHOD_STORED = 0;
    private static final int ZIP_METHOD_DEFLATED = 8;
    private static final int ZIP_FLAG_ENCRYPTED = 0x0001;
    private static final int ZIP_FLAG_DATA_DESCRIPTOR = 0x0008;
    private static final int ZIP_FLAG_UTF8 = 1 << 11; // 0x0800 general-purpose bit 11

    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int UTF8_FLAG = 1 << 8;

    private static final int ATTR_VERSION_CODE = 0x0101021b;
    private static final int ATTR_VERSION_NAME = 0x0101021c;
    private static final int ATTR_VERSION_CODE_MAJOR = 0x01010577;

    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_INT_DEC = 0x10;
    private static final int TYPE_INT_HEX = 0x11;

    private static final String MANIFEST_ENTRY_NAME = "AndroidManifest.xml";

    static final Pattern PACKAGE_NAME_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    static final class ApkMetadata {
        final String packageName;
        final Long versionCode;
        final String versionName;
        final long totalBytes;

        ApkMetadata(String packageName, Long versionCode, String versionName, long totalBytes) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.totalBytes = totalBytes;
        }
    }

    private ApkManifestInspector() {}

    static boolean isValidPackageName(String pkg) {
        return pkg != null && pkg.length() <= 255 && PACKAGE_NAME_PATTERN.matcher(pkg).matches();
    }

    /**
     * Copies {@code source} into {@code target} while enforcing a strict non-empty {@code maxBytes}
     * upper bound.
     */
    static long copyBoundedStream(InputStream source, OutputStream target, long maxBytes) throws IOException {
        if (source == null || target == null) {
            throw new IllegalArgumentException("source and target are required");
        }
        long limit = maxBytes > 0 ? maxBytes : MAX_APK_STREAM_BYTES;
        byte[] buf = new byte[COPY_CHUNK_BYTES];
        long total = 0L;
        int n;
        while ((n = source.read(buf)) != -1) {
            if (n == 0) {
                continue;
            }
            total += n;
            if (total > limit) {
                throw new IOException("APK stream exceeds " + limit + "-byte limit");
            }
            target.write(buf, 0, n);
        }
        if (total == 0L) {
            throw new IOException("Invalid APK stream: empty (0 bytes)");
        }
        return total;
    }

    static ApkMetadata inspectCentralDirectory(FileChannel channel) throws IOException {
        return inspectCentralDirectory(channel, null);
    }

    /**
     * Inspects a staged APK via its seekable {@link FileChannel} by resolving
     * {@code AndroidManifest.xml} exclusively from the authoritative ZIP Central Directory.
     */
    static ApkMetadata inspectCentralDirectory(
            FileChannel channel,
            String forbiddenPackageName
    ) throws IOException {
        if (channel == null) {
            throw new IllegalArgumentException("channel is required");
        }
        long fileSize = channel.size();
        if (fileSize < ZIP_EOCD_MIN_SIZE) {
            throw new IOException("Truncated or invalid APK: file size (" + fileSize + " bytes) smaller than ZIP EOCD");
        }
        if (fileSize > MAX_APK_STREAM_BYTES) {
            throw new IOException("APK exceeds " + MAX_APK_STREAM_BYTES + "-byte limit: " + fileSize);
        }

        // 1. Locate the authoritative ZIP End of Central Directory (0x06054b50) in the trailing
        //    min(fileSize, 65557) bytes, scanning backwards from EOF and matching
        //    pos + 22 + commentLen == tailLen (continuing backwards past any literal PK\x05\x06
        //    bytes inside a legitimate ZIP comment, matching Android apksig and libziparchive).
        int tailLen = (int) Math.min(fileSize, (long) ZIP_MAX_EOCD_SEARCH);
        long tailStartOffset = fileSize - tailLen;
        byte[] tail = new byte[tailLen];
        readFullyAt(channel, tailStartOffset, tail, 0, tailLen);

        int eocdPosInTail = -1;
        for (int pos = tailLen - ZIP_EOCD_MIN_SIZE; pos >= 0; pos--) {
            if (tail[pos] == 0x50
                    && tail[pos + 1] == 0x4b
                    && tail[pos + 2] == 0x05
                    && tail[pos + 3] == 0x06) {
                int candidateCommentLen = readU16(tail, pos + 20);
                if (pos + ZIP_EOCD_MIN_SIZE + candidateCommentLen == tailLen) {
                    eocdPosInTail = pos;
                    break;
                }
            }
        }
        if (eocdPosInTail < 0) {
            throw new IOException("Truncated or corrupt APK: missing ZIP End-of-Central-Directory");
        }

        long eocdOffset = tailStartOffset + eocdPosInTail;
        int diskNum = readU16(tail, eocdPosInTail + 4);
        int cdStartDisk = readU16(tail, eocdPosInTail + 6);
        int cdRecordsOnDisk = readU16(tail, eocdPosInTail + 8);
        int totalCdRecords = readU16(tail, eocdPosInTail + 10);
        long cdSize = readU32(tail, eocdPosInTail + 12);
        long cdOffset = readU32(tail, eocdPosInTail + 16);
        int commentLen = readU16(tail, eocdPosInTail + 20);

        if (diskNum == 0xFFFF
                || cdStartDisk == 0xFFFF
                || cdRecordsOnDisk == 0xFFFF
                || totalCdRecords == 0xFFFF
                || cdSize == 0xFFFFFFFFL
                || cdOffset == 0xFFFFFFFFL
                || commentLen == 0xFFFF) {
            throw new IOException("Unsupported ZIP64 End-of-Central-Directory in APK");
        }
        if (eocdOffset >= ZIP64_EOCD_LOCATOR_SIZE) {
            long maybeLocatorSig;
            if (eocdPosInTail >= ZIP64_EOCD_LOCATOR_SIZE) {
                maybeLocatorSig = readU32(tail, eocdPosInTail - ZIP64_EOCD_LOCATOR_SIZE);
            } else {
                byte[] locSigBuf = new byte[4];
                readFullyAt(channel, eocdOffset - ZIP64_EOCD_LOCATOR_SIZE, locSigBuf, 0, 4);
                maybeLocatorSig = readU32(locSigBuf, 0);
            }
            if (maybeLocatorSig == ZIP_ZIP64_EOCD_LOCATOR_SIG) {
                throw new IOException("Unsupported ZIP64 EOCD locator in APK");
            }
        }
        if (diskNum != 0 || cdStartDisk != 0 || cdRecordsOnDisk != totalCdRecords) {
            throw new IOException("Multi-disk ZIP archives are not valid Android APKs");
        }
        if (totalCdRecords <= 0) {
            throw new IOException("Invalid APK: empty ZIP Central Directory");
        }
        if (cdSize < ZIP_CD_HEADER_SIZE || cdSize > MAX_CENTRAL_DIR_BYTES) {
            throw new IOException("Invalid ZIP Central Directory size: " + cdSize);
        }
        // Note: APK Signing Block v2/v3 immediately precedes cdOffset; Central Directory occupies
        // [cdOffset, cdOffset + cdSize) <= eocdOffset.
        if (cdOffset < 0L || cdOffset > eocdOffset - cdSize) {
            throw new IOException(
                    "Invalid ZIP Central Directory bounds (offset=" + cdOffset
                            + ", size=" + cdSize + ", eocd=" + eocdOffset + ")"
            );
        }

        // 2. Read and iterate every Central Directory header (0x02014b50).
        int cdLen = (int) cdSize;
        byte[] cdBuf = new byte[cdLen];
        readFullyAt(channel, cdOffset, cdBuf, 0, cdLen);

        CharsetDecoder utf8Decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);

        CdManifestEntry manifestEntry = null;
        int cdPos = 0;
        for (int i = 0; i < totalCdRecords; i++) {
            if (cdPos > cdLen - ZIP_CD_HEADER_SIZE) {
                throw new IOException("Truncated ZIP Central Directory at entry #" + i);
            }
            long cdSig = readU32(cdBuf, cdPos);
            if (cdSig != ZIP_CENTRAL_DIR_HEADER_SIG) {
                throw new IOException(String.format(
                        Locale.ROOT,
                        "Invalid ZIP Central Directory record signature 0x%08x at entry #%d",
                        cdSig,
                        i
                ));
            }

            int gpFlags = readU16(cdBuf, cdPos + 8);
            int method = readU16(cdBuf, cdPos + 10);
            long crc32 = readU32(cdBuf, cdPos + 16);
            long compSize = readU32(cdBuf, cdPos + 20);
            long uncompSize = readU32(cdBuf, cdPos + 24);
            int nameLen = readU16(cdBuf, cdPos + 28);
            int extraLen = readU16(cdBuf, cdPos + 30);
            int entryCommentLen = readU16(cdBuf, cdPos + 32);
            int diskStart = readU16(cdBuf, cdPos + 34);
            long lfhOffset = readU32(cdBuf, cdPos + 42);

            if ((gpFlags & ZIP_FLAG_ENCRYPTED) != 0) {
                throw new IOException("Encrypted ZIP entries are not valid in an Android APK");
            }
            if (diskStart != 0) {
                throw new IOException("Invalid multi-disk Central Directory record in APK");
            }
            long recordTotal = (long) ZIP_CD_HEADER_SIZE + nameLen + extraLen + entryCommentLen;
            if (recordTotal > cdLen - cdPos) {
                throw new IOException("Truncated ZIP Central Directory variable fields at entry #" + i);
            }

            boolean utf8EntryName = (gpFlags & ZIP_FLAG_UTF8) != 0;
            String entryName = decodeEntryNameNoNul(
                    utf8Decoder,
                    cdBuf,
                    cdPos + ZIP_CD_HEADER_SIZE,
                    nameLen,
                    utf8EntryName
            );
            if (MANIFEST_ENTRY_NAME.equals(entryName)) {
                if (manifestEntry != null) {
                    throw new IOException("Invalid APK: duplicate AndroidManifest.xml entry in Central Directory");
                }
                manifestEntry = new CdManifestEntry(method, crc32, compSize, uncompSize, nameLen, lfhOffset);
            } else if (isManifestPathCollision(entryName)) {
                throw new IOException(
                        "Invalid APK: ambiguous AndroidManifest.xml path collision in Central Directory: " + entryName
                );
            }

            cdPos += (int) recordTotal;
        }

        for (int rem = cdPos; rem < cdLen; rem++) {
            if (cdBuf[rem] != 0) {
                throw new IOException("Invalid APK: undeclared trailing data in ZIP Central Directory");
            }
        }

        if (manifestEntry == null) {
            throw new IOException("Invalid APK: AndroidManifest.xml not found in Central Directory");
        }

        // 3. Seek to the single authoritative CD entry's Local File Header (0x04034b50), validate
        //    consistency, inflate using CD's authoritative sizes, and verify CRC-32.
        byte[] manifestBytes = extractManifestFromLocalRecord(channel, manifestEntry, cdOffset, utf8Decoder);

        // 4. Parse binary AndroidManifest.xml (ResXMLTree 0x0003) and enforce self-package rejection.
        ParsedManifest parsed = parseBinaryAndroidManifest(manifestBytes);
        if (!isValidPackageName(parsed.packageName)) {
            throw new IOException("APK AndroidManifest.xml carries invalid package name: " + parsed.packageName);
        }
        if (forbiddenPackageName != null && forbiddenPackageName.equals(parsed.packageName)) {
            throw new SecurityException("Refusing to install SIMP's own package: " + parsed.packageName);
        }

        return new ApkMetadata(
                parsed.packageName,
                parsed.versionCode,
                parsed.versionName,
                fileSize
        );
    }

    private static final class CdManifestEntry {
        final int method;
        final long crc32;
        final long compSize;
        final long uncompSize;
        final int nameLen;
        final long lfhOffset;

        CdManifestEntry(int method, long crc32, long compSize, long uncompSize, int nameLen, long lfhOffset) {
            this.method = method;
            this.crc32 = crc32;
            this.compSize = compSize;
            this.uncompSize = uncompSize;
            this.nameLen = nameLen;
            this.lfhOffset = lfhOffset;
        }
    }

    private static byte[] extractManifestFromLocalRecord(
            FileChannel channel,
            CdManifestEntry entry,
            long cdOffset,
            CharsetDecoder utf8Decoder
    ) throws IOException {
        if (entry.compSize == 0xFFFFFFFFL
                || entry.uncompSize == 0xFFFFFFFFL
                || entry.lfhOffset == 0xFFFFFFFFL) {
            throw new IOException("Unsupported ZIP64 AndroidManifest.xml entry in APK");
        }
        if (entry.uncompSize < 8L || entry.uncompSize > MAX_MANIFEST_BYTES) {
            throw new IOException("Invalid AndroidManifest.xml uncompressed size: " + entry.uncompSize);
        }
        if (entry.compSize < 0L || entry.compSize > MAX_MANIFEST_BYTES * 2L) {
            throw new IOException("Invalid AndroidManifest.xml compressed size: " + entry.compSize);
        }
        if (entry.method == ZIP_METHOD_STORED && entry.compSize != entry.uncompSize) {
            throw new IOException("Mismatched STORED sizes in Central Directory for AndroidManifest.xml");
        }
        if (entry.method != ZIP_METHOD_STORED && entry.method != ZIP_METHOD_DEFLATED) {
            throw new IOException("Unsupported ZIP compression method on AndroidManifest.xml: " + entry.method);
        }
        if (entry.lfhOffset < 0L || entry.lfhOffset > cdOffset - (ZIP_LFH_HEADER_SIZE + entry.nameLen)) {
            throw new IOException("Invalid Local File Header offset for AndroidManifest.xml: " + entry.lfhOffset);
        }

        byte[] lfh = new byte[ZIP_LFH_HEADER_SIZE];
        readFullyAt(channel, entry.lfhOffset, lfh, 0, ZIP_LFH_HEADER_SIZE);
        long lfhSig = readU32(lfh, 0);
        if (lfhSig != ZIP_LOCAL_FILE_HEADER_SIG) {
            throw new IOException(String.format(
                    Locale.ROOT,
                    "Invalid Local File Header signature 0x%08x for AndroidManifest.xml at offset %d",
                    lfhSig,
                    entry.lfhOffset
            ));
        }

        int lfhFlags = readU16(lfh, 6);
        int lfhMethod = readU16(lfh, 8);
        long lfhCrc32 = readU32(lfh, 14);
        long lfhCompSize = readU32(lfh, 18);
        long lfhUncompSize = readU32(lfh, 22);
        int lfhNameLen = readU16(lfh, 26);
        int lfhExtraLen = readU16(lfh, 28);

        if ((lfhFlags & ZIP_FLAG_ENCRYPTED) != 0) {
            throw new IOException("Encrypted Local File Header on AndroidManifest.xml");
        }
        if (lfhMethod != entry.method) {
            throw new IOException("Compression method mismatch between Local File Header and Central Directory");
        }
        if (lfhNameLen != entry.nameLen) {
            throw new IOException("Filename length mismatch between Local File Header and Central Directory");
        }
        if (lfhCompSize == 0xFFFFFFFFL || lfhUncompSize == 0xFFFFFFFFL) {
            throw new IOException("Unsupported ZIP64 Local File Header on AndroidManifest.xml");
        }

        byte[] lfhNameBuf = new byte[lfhNameLen];
        readFullyAt(channel, entry.lfhOffset + ZIP_LFH_HEADER_SIZE, lfhNameBuf, 0, lfhNameLen);
        String lfhName = decodeEntryNameNoNul(
                utf8Decoder,
                lfhNameBuf,
                0,
                lfhNameLen,
                (lfhFlags & ZIP_FLAG_UTF8) != 0
        );
        if (!MANIFEST_ENTRY_NAME.equals(lfhName)) {
            throw new IOException("Filename mismatch between Local File Header and Central Directory: " + lfhName);
        }

        // When bit-3 (0x0008, Data Descriptor) is absent on the LFH, libziparchive requires LFH
        // CRC-32 and sizes to match the Central Directory; when bit-3 IS set (e.g. streaming
        // DEFLATE with LFH sizes == 0), Central Directory carries the authoritative sizes & CRC-32.
        if ((lfhFlags & ZIP_FLAG_DATA_DESCRIPTOR) == 0) {
            if (lfhCrc32 != entry.crc32
                    || lfhCompSize != entry.compSize
                    || lfhUncompSize != entry.uncompSize) {
                throw new IOException("Size or CRC-32 mismatch between Local File Header and Central Directory");
            }
        }

        long dataOffset = entry.lfhOffset + ZIP_LFH_HEADER_SIZE + lfhNameLen + lfhExtraLen;
        long payloadBytesLen = (entry.method == ZIP_METHOD_STORED) ? entry.uncompSize : entry.compSize;
        if (dataOffset < 0L || dataOffset > cdOffset - payloadBytesLen) {
            throw new IOException("AndroidManifest.xml payload overlaps Central Directory");
        }

        byte[] rawPayload = new byte[(int) payloadBytesLen];
        readFullyAt(channel, dataOffset, rawPayload, 0, (int) payloadBytesLen);

        byte[] manifestBytes = (entry.method == ZIP_METHOD_STORED)
                ? rawPayload
                : inflateExact(rawPayload, (int) entry.uncompSize);

        CRC32 crc = new CRC32();
        crc.update(manifestBytes);
        long actualCrc32 = crc.getValue() & 0xFFFFFFFFL;
        if (actualCrc32 != entry.crc32) {
            throw new IOException(String.format(
                    Locale.ROOT,
                    "CRC-32 mismatch on AndroidManifest.xml (expected 0x%08x, got 0x%08x)",
                    entry.crc32,
                    actualCrc32
            ));
        }
        return manifestBytes;
    }

    private static byte[] inflateExact(byte[] compressed, int expectedUncompressedSize) throws IOException {
        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(compressed, 0, compressed.length);
            byte[] out = new byte[expectedUncompressedSize];
            int offset = 0;
            boolean fedDummyByte = false;
            byte[] dummy = new byte[]{0};
            byte[] overflowProbe = new byte[16];

            while (!inflater.finished()) {
                int remainingSpace = expectedUncompressedSize - offset;
                int produced = (remainingSpace > 0)
                        ? inflater.inflate(out, offset, remainingSpace)
                        : inflater.inflate(overflowProbe, 0, overflowProbe.length);
                if (produced > 0) {
                    if (remainingSpace == 0) {
                        throw new IOException("Inflated AndroidManifest.xml exceeds Central Directory uncompressedSize");
                    }
                    offset += produced;
                } else if (inflater.needsDictionary()) {
                    throw new IOException("Preset dictionary not supported in APK DEFLATE entry");
                } else if (inflater.needsInput()) {
                    if (!fedDummyByte) {
                        // Raw nowrap zlib streams occasionally require 1 trailing dummy byte to flush final symbol.
                        fedDummyByte = true;
                        inflater.setInput(dummy, 0, 1);
                    } else {
                        throw new EOFException("Truncated DEFLATE stream in AndroidManifest.xml");
                    }
                } else if (inflater.finished()) {
                    break;
                } else {
                    throw new IOException("Stalled DEFLATE stream in AndroidManifest.xml");
                }
            }
            if (offset != expectedUncompressedSize) {
                throw new IOException("Inflated AndroidManifest.xml size (" + offset
                        + ") does not match Central Directory uncompressedSize (" + expectedUncompressedSize + ")");
            }
            return out;
        } catch (DataFormatException dfe) {
            throw new IOException("Corrupt DEFLATE data in AndroidManifest.xml", dfe);
        } finally {
            inflater.end();
        }
    }

    private static String decodeEntryNameNoNul(
            CharsetDecoder utf8Decoder,
            byte[] buf,
            int off,
            int len,
            boolean strictUtf8
    ) throws IOException {
        for (int i = 0; i < len; i++) {
            if (buf[off + i] == 0) {
                throw new IOException("Invalid APK: NUL byte in ZIP entry name");
            }
        }
        if (!strictUtf8) {
            return new String(buf, off, len, StandardCharsets.ISO_8859_1);
        }
        utf8Decoder.reset();
        try {
            CharBuffer chars = utf8Decoder.decode(ByteBuffer.wrap(buf, off, len));
            return chars.toString();
        } catch (CharacterCodingException cce) {
            throw new IOException("Invalid APK: malformed UTF-8 in ZIP entry name", cce);
        }
    }

    /**
     * Detects non-canonical root path collisions such as {@code "/AndroidManifest.xml"},
     * {@code "./AndroidManifest.xml"}, {@code "a/../AndroidManifest.xml"},
     * {@code "\\AndroidManifest.xml"}, {@code "AndroidManifest.xml/"}, or case-folded
     * {@code "androidmanifest.xml"}.
     */
    static boolean isManifestPathCollision(String entryName) {
        if (entryName == null || entryName.isEmpty() || MANIFEST_ENTRY_NAME.equals(entryName)) {
            return false;
        }
        if (MANIFEST_ENTRY_NAME.equalsIgnoreCase(entryName)) {
            return true;
        }
        String slashNormalized = entryName.replace('\\', '/');
        String[] parts = slashNormalized.split("/");
        List<String> segments = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
            } else {
                segments.add(part);
            }
        }
        return segments.size() == 1 && MANIFEST_ENTRY_NAME.equalsIgnoreCase(segments.get(0));
    }

    private static void readFullyAt(
            FileChannel channel,
            long fileOffset,
            byte[] dst,
            int dstOff,
            int len
    ) throws IOException {
        if (len == 0) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(dst, dstOff, len);
        long pos = fileOffset;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) {
                throw new EOFException("Unexpected EOF while reading APK at offset " + pos);
            }
            pos += n;
        }
    }

    static final class ParsedManifest {
        final String packageName;
        final Long versionCode;
        final String versionName;

        ParsedManifest(String packageName, Long versionCode, String versionName) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.versionName = versionName;
        }
    }

    /** Parses Android Binary XML ({@code ResXMLTree}) for the root {@code <manifest>} element. */
    static ParsedManifest parseBinaryAndroidManifest(byte[] axml) throws IOException {
        if (axml == null || axml.length < 8) {
            throw new IOException("Binary AndroidManifest.xml is too short");
        }
        int rootType = readU16(axml, 0);
        int rootHeaderSize = readU16(axml, 2);
        long rootSize = readU32(axml, 4);
        if (rootType != RES_XML_TYPE || rootHeaderSize < 8 || rootSize < rootHeaderSize) {
            throw new IOException("AndroidManifest.xml is not a valid Android binary XML tree");
        }

        int limit = (int) Math.min(axml.length, rootSize);
        StringPool strings = null;
        int[] resourceIds = null;

        int pos = rootHeaderSize;
        while (pos + 8 <= limit) {
            int chunkType = readU16(axml, pos);
            int chunkHeaderSize = readU16(axml, pos + 2);
            long chunkSizeLong = readU32(axml, pos + 4);
            if (chunkHeaderSize < 8 || chunkSizeLong < chunkHeaderSize || pos + chunkSizeLong > limit) {
                throw new IOException("Malformed binary XML chunk in AndroidManifest.xml");
            }
            int chunkSize = (int) chunkSizeLong;

            if (chunkType == RES_STRING_POOL_TYPE) {
                strings = StringPool.parse(axml, pos, chunkHeaderSize, chunkSize);
            } else if (chunkType == RES_XML_RESOURCE_MAP_TYPE) {
                int count = (chunkSize - chunkHeaderSize) / 4;
                resourceIds = new int[count];
                for (int i = 0; i < count; i++) {
                    resourceIds[i] = readI32(axml, pos + chunkHeaderSize + (i * 4));
                }
            } else if (chunkType == RES_XML_START_ELEMENT_TYPE) {
                if (strings == null) {
                    throw new IOException("Binary XML element appeared before string pool");
                }
                int extPos = pos + chunkHeaderSize;
                if (extPos + 20 > pos + chunkSize) {
                    throw new IOException("Truncated ResXMLTree_attrExt in AndroidManifest.xml");
                }
                int elemNameIdx = readI32(axml, extPos + 4);
                String elemName = strings.get(elemNameIdx);
                if (!"manifest".equals(elemName)) {
                    throw new IOException("AndroidManifest.xml root element is not <manifest>: " + elemName);
                }

                int attrStart = readU16(axml, extPos + 8);
                int attrSize = readU16(axml, extPos + 10);
                int attrCount = readU16(axml, extPos + 12);
                if (attrSize < 20) {
                    throw new IOException("Invalid binary XML attribute stride: " + attrSize);
                }
                String pkg = null;
                Integer versionMinor = null;
                int versionMajor = 0;
                String versionName = null;

                long chunkEndLong = (long) pos + (long) chunkSize;
                for (int i = 0; i < attrCount; i++) {
                    long aPosLong = (long) extPos + (long) attrStart + ((long) i * (long) attrSize);
                    if (aPosLong < 0L || aPosLong + 20L > chunkEndLong) {
                        throw new IOException("Truncated ResXMLTree_attribute");
                    }
                    int aPos = (int) aPosLong;
                    int nsIdx = readI32(axml, aPos);
                    int nameIdx = readI32(axml, aPos + 4);
                    int rawValueIdx = readI32(axml, aPos + 8);
                    int dataType = axml[aPos + 15] & 0xFF;
                    int data = readI32(axml, aPos + 16);

                    String attrName = strings.get(nameIdx);
                    String attrNs = nsIdx >= 0 ? strings.get(nsIdx) : null;
                    boolean unnamespaced = (nsIdx < 0) || (attrNs != null && attrNs.isEmpty());
                    int resId = (resourceIds != null && nameIdx >= 0 && nameIdx < resourceIds.length)
                            ? resourceIds[nameIdx]
                            : 0;

                    if ("package".equals(attrName)) {
                        if (!unnamespaced) {
                            throw new IOException("Unexpected namespaced package attribute on <manifest>");
                        }
                        if (pkg != null) {
                            throw new IOException("Duplicate package attribute on <manifest>");
                        }
                        if (dataType != TYPE_STRING && dataType != 0) {
                            throw new IOException("Invalid dataType for <manifest> package attribute: " + dataType);
                        }
                        pkg = resolveStringAttr(strings, rawValueIdx, dataType, data);
                    } else if (resId == ATTR_VERSION_CODE || "versionCode".equals(attrName)) {
                        if (dataType == TYPE_INT_DEC || dataType == TYPE_INT_HEX) {
                            versionMinor = data;
                        }
                    } else if (resId == ATTR_VERSION_CODE_MAJOR || "versionCodeMajor".equals(attrName)) {
                        if (dataType == TYPE_INT_DEC || dataType == TYPE_INT_HEX) {
                            versionMajor = data;
                        }
                    } else if (resId == ATTR_VERSION_NAME || "versionName".equals(attrName)) {
                        versionName = resolveStringAttr(strings, rawValueIdx, dataType, data);
                    }
                }

                if (pkg == null || pkg.isEmpty()) {
                    throw new IOException("AndroidManifest.xml <manifest> has no package attribute");
                }
                Long combinedVersion = versionMinor != null
                        ? ((((long) versionMajor) << 32) | (versionMinor.longValue() & 0xFFFFFFFFL))
                        : null;
                return new ParsedManifest(pkg, combinedVersion, versionName);
            }

            pos += chunkSize;
        }
        throw new IOException("AndroidManifest.xml contains no <manifest> element");
    }

    private static String resolveStringAttr(
            StringPool pool,
            int rawValueIdx,
            int dataType,
            int data
    ) throws IOException {
        if (dataType == TYPE_STRING && data < 0) {
            throw new IOException("Negative string pool index on TYPE_STRING attribute in AndroidManifest.xml");
        }
        boolean hasRaw = rawValueIdx >= 0;
        boolean hasTypedString = (dataType == TYPE_STRING && data >= 0);
        String rawStr = null;
        if (hasRaw) {
            rawStr = pool.get(rawValueIdx);
            if (rawStr == null) {
                throw new IOException("Out-of-bounds rawValue string index in AndroidManifest.xml: " + rawValueIdx);
            }
        }
        String typedStr = null;
        if (hasTypedString) {
            typedStr = pool.get(data);
            if (typedStr == null) {
                throw new IOException("Out-of-bounds typed string index in AndroidManifest.xml: " + data);
            }
        }
        if (hasRaw && hasTypedString && !rawStr.equals(typedStr)) {
            throw new IOException("Conflicting rawValue and typed string value in AndroidManifest.xml attribute");
        }
        if (hasTypedString) {
            return typedStr;
        }
        return hasRaw ? rawStr : null;
    }

    private static final class StringPool {
        private final byte[] buf;
        private final int stringsBase;
        private final int chunkEnd;
        private final int[] offsets;
        private final boolean utf8;

        private StringPool(byte[] buf, int stringsBase, int chunkEnd, int[] offsets, boolean utf8) {
            this.buf = buf;
            this.stringsBase = stringsBase;
            this.chunkEnd = chunkEnd;
            this.offsets = offsets;
            this.utf8 = utf8;
        }

        static StringPool parse(byte[] axml, int chunkStart, int headerSize, int chunkSize) throws IOException {
            if (headerSize < 28 || chunkStart + 28 > axml.length) {
                throw new IOException("Truncated ResStringPool_header");
            }
            long stringCountLong = readU32(axml, chunkStart + 8);
            int flags = readI32(axml, chunkStart + 16);
            long stringsStartLong = readU32(axml, chunkStart + 20);
            int chunkEnd = chunkStart + chunkSize;

            if (stringCountLong > 1_000_000L || stringsStartLong > chunkSize) {
                throw new IOException("Invalid ResStringPool bounds");
            }
            int stringCount = (int) stringCountLong;
            int offsetsStart = chunkStart + headerSize;
            if (offsetsStart + (stringCount * 4L) > chunkEnd) {
                throw new IOException("Truncated ResStringPool offsets table");
            }
            int[] offsets = new int[stringCount];
            for (int i = 0; i < stringCount; i++) {
                offsets[i] = readI32(axml, offsetsStart + (i * 4));
            }
            return new StringPool(
                    axml,
                    chunkStart + (int) stringsStartLong,
                    chunkEnd,
                    offsets,
                    (flags & UTF8_FLAG) != 0
            );
        }

        String get(int index) {
            if (index < 0 || index >= offsets.length) {
                return null;
            }
            int offset = offsets[index];
            if (offset < 0) {
                return null;
            }
            int p = stringsBase + offset;
            if (p < stringsBase || p >= chunkEnd) {
                return null;
            }
            if (utf8) {
                // Skip UTF-16 char length (1 or 2 bytes)
                int b0 = buf[p++] & 0xFF;
                if ((b0 & 0x80) != 0) {
                    if (p >= chunkEnd) return null;
                    p++;
                }
                if (p >= chunkEnd) return null;
                // Read UTF-8 byte length (1 or 2 bytes)
                int len = buf[p++] & 0xFF;
                if ((len & 0x80) != 0) {
                    if (p >= chunkEnd) return null;
                    len = ((len & 0x7F) << 8) | (buf[p++] & 0xFF);
                }
                if (len < 0 || p + len > chunkEnd) {
                    return null;
                }
                return new String(buf, p, len, StandardCharsets.UTF_8);
            } else {
                if (p + 2 > chunkEnd) return null;
                int u16Len = readU16(buf, p);
                p += 2;
                if ((u16Len & 0x8000) != 0) {
                    if (p + 2 > chunkEnd) return null;
                    u16Len = ((u16Len & 0x7FFF) << 16) | readU16(buf, p);
                    p += 2;
                }
                long byteLen = u16Len * 2L;
                if (byteLen < 0 || p + byteLen > chunkEnd) {
                    return null;
                }
                return new String(buf, p, (int) byteLen, StandardCharsets.UTF_16LE);
            }
        }
    }

    private static int readU16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int readI32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static long readU32(byte[] b, int off) {
        return readI32(b, off) & 0xFFFFFFFFL;
    }
}
