package com.oshare.airdrop.net;

import android.content.Context;

import com.oshare.airdrop.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 安装期白名单双段（{@code __versions} + {@code __version_ext_crcs}）CRC 动态同步器。
 *
 * <p>部分 ColorOS 17 / Android 16 SM8850 设备搭载官方 OGKI 编译基线
 * （{@code 6.12.69-android16-6-...-abogki...-4k}），其原厂 {@code qca_cld3_peach_v2.ko}
 * 与标准本地构建基线（{@code 6.12.69-android16-6-o-ge45e65e309c0-4k}）存在 12 个 QMI / IPA / CNSS
 * 导出符号的 modversions CRC 差异，但经全量 AArch64 反汇编确认，对应 8 个调用点共 684 条指令的
 * 结构体偏移、参数布局与调用约定完全一致（0 处 ABI 变化）。
 *
 * <p>本类严格遵循「宁可拒绝也不越界」原则：
 * <ol>
 *   <li>仅当本机原厂 {@code qca_cld3_peach_v2.ko} 与随包模块均为 ELF64 AArch64 且满足同源
 *       {@code 6.12.x-android16-6-...-4k} KMI {@code vermagic} 时才允许同步；</li>
 *   <li>若存在任何不在 12 符号白名单内的 CRC 差异（包括 {@code module_layout} 或任意非白名单内核符号），
 *       立即拒绝修改一个字节并记录拒绝原因；</li>
 *   <li>仅当全部差异均落在白名单内时，同步更新目标 {@code .ko} 的 {@code __versions} 与
 *       {@code __version_ext_crcs} 两段 CRC，并写入 {@code qca-crc-sync.meta} 供增量解包、
 *       版本更新检测与开机模块同步复用。</li>
 * </ol>
 */
public final class KoCrcSync {
    private static final String TAG = "OPAirDrop";
    static final String QCA_KO_NAME = "qca_cld3_peach_v2.ko";
    static final String META_FILE_NAME = "qca-crc-sync.meta";
    private static final String TMP_STOCK_NAME = ".stock_qca.tmp";

    private static final int ELF_CLASS_64 = 2;
    private static final int ELF_DATA_LSB = 1;
    private static final int EM_AARCH64 = 183;
    private static final int MODVERSION_ENTRY_SIZE = 64;

    private static final Pattern COMPATIBLE_VERMAGIC = Pattern.compile(
            "^6\\.12\\.\\d+-android16-6(?:-[^ ]+)?-4k SMP preempt mod_unload modversions aarch64$");

    /**
     * 经实机 AArch64 反汇编逐函数验证 ABI 完全一致的 12 个 QMI / IPA / CNSS 符号白名单。
     */
    static final Set<String> ALLOWED_SYMBOLS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
            "cnss_get_fw_cap",
            "ipa_setup_sys_pipe",
            "ipa_wdi_conn_pipes_per_inst",
            "ipa_wdi_reg_intf_per_inst",
            "ipa_wdi_set_perf_profile_per_inst",
            "qmi_add_lookup",
            "qmi_handle_init",
            "qmi_handle_release",
            "qmi_send_request",
            "qmi_txn_cancel",
            "qmi_txn_init",
            "qmi_txn_wait"
    )));

    private KoCrcSync() {}

    public enum Status {
        ALREADY_MATCHED,
        PATCHED,
        REFUSED_VERMAGIC,
        REFUSED_UNWHITELISTED,
        SKIPPED_NO_STOCK,
        ERROR
    }

    public static final class SyncResult {
        public final Status status;
        public final int patchedCount;
        public final List<String> unwhitelistedSymbols;
        public final String detail;

        SyncResult(Status status, int patchedCount, List<String> unwhitelistedSymbols, String detail) {
            this.status = status;
            this.patchedCount = patchedCount;
            this.unwhitelistedSymbols = unwhitelistedSymbols == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(unwhitelistedSymbols));
            this.detail = detail == null ? "" : detail;
        }
    }

    static final class Meta {
        final String baseSha;
        final String stockKey;
        final String status;
        final String patchedSha;
        final int patchedCount;

        Meta(String baseSha, String stockKey, String status, String patchedSha, int patchedCount) {
            this.baseSha = baseSha == null ? "" : baseSha;
            this.stockKey = stockKey == null ? "" : stockKey;
            this.status = status == null ? "" : status;
            this.patchedSha = patchedSha == null ? "" : patchedSha;
            this.patchedCount = patchedCount;
        }
    }

    static final class VersionEntry {
        final long fileOffset;
        final long crc;

        VersionEntry(long fileOffset, long crc) {
            this.fileOffset = fileOffset;
            this.crc = crc;
        }
    }

    static final class ElfKoInfo {
        final String vermagic;
        final Map<String, VersionEntry> versions;
        final Map<String, VersionEntry> extVersions;

        ElfKoInfo(String vermagic, Map<String, VersionEntry> versions, Map<String, VersionEntry> extVersions) {
            this.vermagic = vermagic == null ? "" : vermagic;
            this.versions = versions;
            this.extVersions = extVersions;
        }
    }

    static boolean isCompatibleVermagic(String vermagic) {
        return vermagic != null && COMPATIBLE_VERMAGIC.matcher(vermagic.trim()).matches();
    }

    /**
     * 检查磁盘上的 {@code qca_cld3_peach_v2.ko} 是否已基于当前 APK 的 {@code bundledBaseSha}
     * 完成了合法的 CRC 同步（用于 {@link DriverSetup#unpack} 避免重复解包 21 MB 文件）。
     */
    public static boolean isCachedValidForBase(File kernelDir, File qcaFile, String bundledBaseSha) {
        if (kernelDir == null || qcaFile == null || !qcaFile.isFile()
                || bundledBaseSha == null || bundledBaseSha.isEmpty()) {
            return false;
        }
        Meta meta = readMeta(new File(kernelDir, META_FILE_NAME));
        if (meta == null || !bundledBaseSha.equals(meta.baseSha) || meta.patchedSha.isEmpty()) {
            return false;
        }
        return meta.patchedSha.equals(DriverSetup.sha256(qcaFile));
    }

    /**
     * 返回基于当前 APK {@code bundledBaseSha} 完成 CRC 同步后的 {@code qca_cld3_peach_v2.ko} SHA-256，
     * 供 {@link DriverSetup#driverUpdateAvailable} 识别“已同步的同版本驱动”，避免误报有新驱动。
     */
    public static String cachedPatchedShaForBase(File kernelDir, String bundledBaseSha) {
        if (kernelDir == null || bundledBaseSha == null || bundledBaseSha.isEmpty()) {
            return "";
        }
        Meta meta = readMeta(new File(kernelDir, META_FILE_NAME));
        if (meta == null || !bundledBaseSha.equals(meta.baseSha)) {
            return "";
        }
        return meta.patchedSha;
    }

    /** 删除缓存元数据（在重新解包原始 {@code qca_cld3_peach_v2.ko} 时调用）。 */
    public static void clearMeta(File kernelDir) {
        if (kernelDir == null) {
            return;
        }
        File f = new File(kernelDir, META_FILE_NAME);
        if (f.exists()) {
            f.delete();
        }
    }

    /**
     * 通过 Root 探测本机原厂 {@code qca_cld3_peach_v2.ko}，并在必要时同步白名单符号 CRC。
     * 必须在后台线程调用；失败或拒绝时不抛出异常，由后续 {@code insmod} 按正常链路处理并输出日志。
     */
    public static SyncResult syncIfNeeded(Context context, File kernelDir, String bundledBaseSha) {
        if (context == null || kernelDir == null || bundledBaseSha == null || bundledBaseSha.isEmpty()) {
            return new SyncResult(Status.ERROR, 0, null, "invalid arguments");
        }
        File targetKo = new File(kernelDir, QCA_KO_NAME);
        if (!targetKo.isFile()) {
            return new SyncResult(Status.ERROR, 0, null, "target ko missing");
        }

        String probeCmd =
                "for p in /vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko /vendor/lib/modules/qca_cld3_peach_v2.ko; do\n"
                + "  if [ -f \"$p\" ]; then\n"
                + "    ST=$(stat -c '%s:%Y' \"$p\" 2>/dev/null)\n"
                + "    echo \"STOCK=$p|$ST|$(uname -r)\"\n"
                + "    exit 0\n"
                + "  fi\n"
                + "done\n"
                + "echo \"STOCK=NONE\"\n";
        Su.Result probe = Su.sh(probeCmd, 5_000L);
        if (!probe.ok()) {
            Log.i(TAG, "crc-sync| skip: stock probe failed (rc=" + probe.exit + ")");
            return new SyncResult(Status.SKIPPED_NO_STOCK, 0, null, "probe failed");
        }
        String stockLine = "";
        for (String raw : probe.output.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("STOCK=")) {
                stockLine = line.substring("STOCK=".length()).trim();
                break;
            }
        }
        if (stockLine.isEmpty() || "NONE".equals(stockLine)) {
            Log.i(TAG, "crc-sync| skip: stock qca_cld3_peach_v2.ko not found");
            return new SyncResult(Status.SKIPPED_NO_STOCK, 0, null, "stock ko not found");
        }
        int bar = stockLine.indexOf('|');
        String stockPath = bar > 0 ? stockLine.substring(0, bar) : stockLine;
        String stockKey = stockLine;

        File metaFile = new File(kernelDir, META_FILE_NAME);
        Meta existing = readMeta(metaFile);
        String diskSha = DriverSetup.sha256(targetKo);
        if (existing != null
                && bundledBaseSha.equals(existing.baseSha)
                && stockKey.equals(existing.stockKey)
                && !existing.patchedSha.isEmpty()
                && existing.patchedSha.equals(diskSha)) {
            Log.i(TAG, "crc-sync| cached status=" + existing.status
                    + " patched=" + existing.patchedCount + " stock=" + stockPath);
            Status st = "patched".equals(existing.status) ? Status.PATCHED : Status.ALREADY_MATCHED;
            return new SyncResult(st, existing.patchedCount, null, "cached");
        }

        // 若本机刚经历 OTA（stockKey 变化）且磁盘上仍是上次 patch 过的版本，先从 APK 资产恢复干净原版再同步。
        if (!bundledBaseSha.equals(diskSha)) {
            try {
                reextractBundledQca(context, targetKo);
                diskSha = DriverSetup.sha256(targetKo);
            } catch (IOException e) {
                Log.w(TAG, "crc-sync| re-extract clean ko failed: " + e.getMessage());
                return new SyncResult(Status.ERROR, 0, null, "re-extract failed: " + e.getMessage());
            }
        }

        File stockTmp = new File(kernelDir, TMP_STOCK_NAME);
        try {
            File readableStock = new File(stockPath);
            File stockToRead;
            if (readableStock.isFile() && readableStock.canRead()) {
                stockToRead = readableStock;
            } else {
                String copyCmd = "cp -f " + DriverSetup.quote(stockPath) + " "
                        + DriverSetup.quote(stockTmp.getAbsolutePath())
                        + " && chmod 0644 " + DriverSetup.quote(stockTmp.getAbsolutePath()) + "\n";
                Su.Result cp = Su.sh(copyCmd, 10_000L);
                if (!cp.ok() || !stockTmp.isFile()) {
                    Log.w(TAG, "crc-sync| failed to stage stock ko (rc=" + cp.exit + ")");
                    return new SyncResult(Status.ERROR, 0, null, "stage stock ko failed");
                }
                stockToRead = stockTmp;
            }

            SyncResult result = syncKoFile(targetKo, stockToRead);
            String finalSha = DriverSetup.sha256(targetKo);
            if (result.status == Status.ALREADY_MATCHED) {
                writeMeta(metaFile, new Meta(bundledBaseSha, stockKey, "matched", finalSha, 0));
                Log.i(TAG, "crc-sync| matched 0 diffs (stock=" + stockPath + ")");
            } else if (result.status == Status.PATCHED) {
                writeMeta(metaFile, new Meta(bundledBaseSha, stockKey, "patched", finalSha, result.patchedCount));
                Log.i(TAG, "crc-sync| patched " + result.patchedCount + " whitelisted symbols from "
                        + stockPath + " (sha=" + shortSha(finalSha) + ")");
            } else if (result.status == Status.REFUSED_UNWHITELISTED) {
                Log.w(TAG, "crc-sync| REFUSED unwhitelisted CRC diff(s): " + result.unwhitelistedSymbols
                        + " (stock=" + stockPath + ")");
            } else if (result.status == Status.REFUSED_VERMAGIC) {
                Log.w(TAG, "crc-sync| REFUSED incompatible vermagic: " + result.detail);
            } else {
                Log.w(TAG, "crc-sync| error: " + result.detail);
            }
            return result;
        } finally {
            if (stockTmp.exists()) {
                stockTmp.delete();
            }
        }
    }

    /**
     * 纯本地文件级同步逻辑（无 Android / Root 依赖，便于纯 JVM 单元测试直接调用）。
     */
    public static SyncResult syncKoFile(File targetKo, File stockKo) {
        if (targetKo == null || !targetKo.isFile() || stockKo == null || !stockKo.isFile()) {
            return new SyncResult(Status.ERROR, 0, null, "missing target or stock ko");
        }
        ElfKoInfo target;
        ElfKoInfo stock;
        try {
            target = parseElfKo(targetKo);
            stock = parseElfKo(stockKo);
        } catch (IOException e) {
            return new SyncResult(Status.ERROR, 0, null, "ELF parse failed: " + e.getMessage());
        }

        if (!isCompatibleVermagic(target.vermagic) || !isCompatibleVermagic(stock.vermagic)) {
            return new SyncResult(Status.REFUSED_VERMAGIC, 0, null,
                    "target=" + target.vermagic + " stock=" + stock.vermagic);
        }

        Map<String, Long> toPatch = new LinkedHashMap<>();
        List<String> unwhitelisted = new ArrayList<>();

        for (Map.Entry<String, VersionEntry> entry : target.versions.entrySet()) {
            String sym = entry.getKey();
            long targetCrc = entry.getValue().crc;
            VersionEntry stockEntry = stock.versions.get(sym);
            if (stockEntry == null || targetCrc == stockEntry.crc) {
                continue;
            }
            if (ALLOWED_SYMBOLS.contains(sym)) {
                toPatch.put(sym, stockEntry.crc);
            } else {
                unwhitelisted.add(sym);
            }
        }

        // 双保险：若存在 __version_ext_crcs，同样检查其是否存在白名单外的差异。
        for (Map.Entry<String, VersionEntry> entry : target.extVersions.entrySet()) {
            String sym = entry.getKey();
            long targetCrc = entry.getValue().crc;
            VersionEntry stockEntry = stock.extVersions.get(sym);
            if (stockEntry == null) {
                stockEntry = stock.versions.get(sym);
            }
            if (stockEntry == null || targetCrc == stockEntry.crc) {
                continue;
            }
            if (ALLOWED_SYMBOLS.contains(sym)) {
                Long existing = toPatch.get(sym);
                if (existing != null && existing != stockEntry.crc) {
                    return new SyncResult(Status.ERROR, 0, null,
                            "inconsistent stock CRC between __versions and __version_ext_crcs for " + sym);
                }
                toPatch.put(sym, stockEntry.crc);
            } else if (!unwhitelisted.contains(sym)) {
                unwhitelisted.add(sym);
            }
        }

        if (!unwhitelisted.isEmpty()) {
            return new SyncResult(Status.REFUSED_UNWHITELISTED, 0, unwhitelisted,
                    "unwhitelisted symbol diffs: " + unwhitelisted);
        }

        if (toPatch.isEmpty()) {
            return new SyncResult(Status.ALREADY_MATCHED, 0, null, "already matched");
        }

        try {
            applyPatches(targetKo, target, toPatch);
        } catch (IOException e) {
            // 写坏风险：删除目标文件，下次 unpack 自动从 APK 资产重新解包。
            targetKo.delete();
            return new SyncResult(Status.ERROR, 0, null, "patch write failed: " + e.getMessage());
        }

        return new SyncResult(Status.PATCHED, toPatch.size(), null,
                "patched " + toPatch.size() + " symbols");
    }

    private static void applyPatches(File targetKo, ElfKoInfo target, Map<String, Long> toPatch)
            throws IOException {
        byte[] buf8 = new byte[8];
        byte[] buf4 = new byte[4];
        ByteBuffer bb8 = ByteBuffer.wrap(buf8).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer bb4 = ByteBuffer.wrap(buf4).order(ByteOrder.LITTLE_ENDIAN);

        try (RandomAccessFile raf = new RandomAccessFile(targetKo, "rw")) {
            for (Map.Entry<String, Long> entry : toPatch.entrySet()) {
                String sym = entry.getKey();
                long newCrc = entry.getValue() & 0xFFFFFFFFL;

                VersionEntry vEntry = target.versions.get(sym);
                if (vEntry != null) {
                    bb8.clear();
                    bb8.putLong(newCrc);
                    raf.seek(vEntry.fileOffset);
                    raf.write(buf8);
                }

                VersionEntry extEntry = target.extVersions.get(sym);
                if (extEntry != null) {
                    bb4.clear();
                    bb4.putInt((int) newCrc);
                    raf.seek(extEntry.fileOffset);
                    raf.write(buf4);
                }
            }
            raf.getFD().sync();
        }
    }

    /** 解析 ELF64 Little-Endian AArch64 内核模块的 .modinfo / __versions / __version_ext_* 段。 */
    static ElfKoInfo parseElfKo(File file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long fileLen = raf.length();
            if (fileLen < 64) {
                throw new IOException("file too small for ELF64 header");
            }
            byte[] ehdr = new byte[64];
            raf.readFully(ehdr);
            if (ehdr[0] != 0x7f || ehdr[1] != 'E' || ehdr[2] != 'L' || ehdr[3] != 'F') {
                throw new IOException("not an ELF file");
            }
            if ((ehdr[4] & 0xFF) != ELF_CLASS_64 || (ehdr[5] & 0xFF) != ELF_DATA_LSB) {
                throw new IOException("not ELF64 little-endian");
            }
            ByteBuffer hb = ByteBuffer.wrap(ehdr).order(ByteOrder.LITTLE_ENDIAN);
            int eMachine = hb.getShort(18) & 0xFFFF;
            if (eMachine != EM_AARCH64) {
                throw new IOException("unexpected e_machine=" + eMachine);
            }
            long eShoff = hb.getLong(40);
            int eShentsize = hb.getShort(58) & 0xFFFF;
            int eShnum = hb.getShort(60) & 0xFFFF;
            int eShstrndx = hb.getShort(62) & 0xFFFF;
            if (eShentsize < 64 || eShnum <= 0 || eShstrndx >= eShnum) {
                throw new IOException("invalid section header table");
            }
            long shTableEnd = eShoff + (long) eShentsize * eShnum;
            if (eShoff <= 0 || shTableEnd > fileLen) {
                throw new IOException("section header table out of bounds");
            }

            long[] shNameOff = new long[eShnum];
            long[] shOffset = new long[eShnum];
            long[] shSize = new long[eShnum];
            byte[] shBuf = new byte[eShentsize];
            ByteBuffer shBb = ByteBuffer.wrap(shBuf).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < eShnum; i++) {
                raf.seek(eShoff + (long) i * eShentsize);
                raf.readFully(shBuf);
                shNameOff[i] = shBb.getInt(0) & 0xFFFFFFFFL;
                shOffset[i] = shBb.getLong(24);
                shSize[i] = shBb.getLong(32);
            }

            byte[] shstrtab = readSection(raf, fileLen, shOffset[eShstrndx], shSize[eShstrndx], 4 * 1024 * 1024);

            int modinfoIdx = -1;
            int versionsIdx = -1;
            int extCrcsIdx = -1;
            int extNamesIdx = -1;
            for (int i = 0; i < eShnum; i++) {
                String name = readCString(shstrtab, (int) shNameOff[i]);
                if (".modinfo".equals(name)) {
                    modinfoIdx = i;
                } else if ("__versions".equals(name)) {
                    versionsIdx = i;
                } else if ("__version_ext_crcs".equals(name)) {
                    extCrcsIdx = i;
                } else if ("__version_ext_names".equals(name)) {
                    extNamesIdx = i;
                }
            }

            String vermagic = "";
            if (modinfoIdx >= 0) {
                byte[] modinfoBytes = readSection(raf, fileLen, shOffset[modinfoIdx], shSize[modinfoIdx], 1024 * 1024);
                vermagic = extractModinfoValue(modinfoBytes, "vermagic");
            }

            Map<String, VersionEntry> versions = new LinkedHashMap<>();
            if (versionsIdx >= 0) {
                long vOff = shOffset[versionsIdx];
                long vSize = shSize[versionsIdx];
                if (vSize % MODVERSION_ENTRY_SIZE != 0) {
                    throw new IOException("__versions size not multiple of 64: " + vSize);
                }
                byte[] vBytes = readSection(raf, fileLen, vOff, vSize, 8 * 1024 * 1024);
                ByteBuffer vb = ByteBuffer.wrap(vBytes).order(ByteOrder.LITTLE_ENDIAN);
                for (int pos = 0; pos < vBytes.length; pos += MODVERSION_ENTRY_SIZE) {
                    long rawCrc = vb.getLong(pos);
                    String sym = readCStringRange(vBytes, pos + 8, pos + MODVERSION_ENTRY_SIZE);
                    if (!sym.isEmpty()) {
                        versions.put(sym, new VersionEntry(vOff + pos, rawCrc & 0xFFFFFFFFL));
                    }
                }
            }

            Map<String, VersionEntry> extVersions = new LinkedHashMap<>();
            if (extCrcsIdx >= 0 && extNamesIdx >= 0) {
                long cOff = shOffset[extCrcsIdx];
                long cSize = shSize[extCrcsIdx];
                if (cSize % 4 != 0) {
                    throw new IOException("__version_ext_crcs size not multiple of 4: " + cSize);
                }
                byte[] cBytes = readSection(raf, fileLen, cOff, cSize, 4 * 1024 * 1024);
                byte[] nBytes = readSection(raf, fileLen, shOffset[extNamesIdx], shSize[extNamesIdx], 4 * 1024 * 1024);
                List<String> extNames = splitNonEmptyCStrings(nBytes);
                int crcCount = cBytes.length / 4;
                if (extNames.size() != crcCount) {
                    throw new IOException("__version_ext_names count (" + extNames.size()
                            + ") != __version_ext_crcs count (" + crcCount + ")");
                }
                ByteBuffer cb = ByteBuffer.wrap(cBytes).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < crcCount; i++) {
                    long crc = cb.getInt(i * 4) & 0xFFFFFFFFL;
                    extVersions.put(extNames.get(i), new VersionEntry(cOff + (long) i * 4, crc));
                }
            }

            return new ElfKoInfo(vermagic, versions, extVersions);
        }
    }

    private static byte[] readSection(RandomAccessFile raf, long fileLen, long offset, long size, int maxSize)
            throws IOException {
        if (offset < 0 || size < 0 || size > maxSize || offset + size > fileLen) {
            throw new IOException("section out of bounds: off=" + offset + " size=" + size);
        }
        byte[] data = new byte[(int) size];
        raf.seek(offset);
        raf.readFully(data);
        return data;
    }

    private static String readCString(byte[] buf, int start) {
        if (start < 0 || start >= buf.length) {
            return "";
        }
        int end = start;
        while (end < buf.length && buf[end] != 0) {
            end++;
        }
        return new String(buf, start, end - start, StandardCharsets.UTF_8);
    }

    private static String readCStringRange(byte[] buf, int start, int limit) {
        int end = start;
        int max = Math.min(limit, buf.length);
        while (end < max && buf[end] != 0) {
            end++;
        }
        return new String(buf, start, end - start, StandardCharsets.UTF_8);
    }

    private static List<String> splitNonEmptyCStrings(byte[] buf) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < buf.length; i++) {
            if (buf[i] == 0) {
                if (i > start) {
                    out.add(new String(buf, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        if (start < buf.length) {
            out.add(new String(buf, start, buf.length - start, StandardCharsets.UTF_8));
        }
        return out;
    }

    private static String extractModinfoValue(byte[] modinfo, String key) {
        String prefix = key + "=";
        for (String item : splitNonEmptyCStrings(modinfo)) {
            if (item.startsWith(prefix)) {
                return item.substring(prefix.length());
            }
        }
        return "";
    }

    private static void reextractBundledQca(Context context, File target) throws IOException {
        if (target.exists()) {
            target.delete();
        }
        try (InputStream in = context.getAssets().open("kernel/" + QCA_KO_NAME);
             FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    static Meta readMeta(File metaFile) {
        if (metaFile == null || !metaFile.isFile()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(metaFile)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            String text = out.toString(StandardCharsets.UTF_8.name());
            String baseSha = "";
            String stockKey = "";
            String status = "";
            String patchedSha = "";
            int patchedCount = 0;
            for (String raw : text.split("\n")) {
                int eq = raw.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = raw.substring(0, eq).trim();
                String v = raw.substring(eq + 1).trim();
                switch (k) {
                    case "baseSha":
                        baseSha = v;
                        break;
                    case "stockKey":
                        stockKey = v;
                        break;
                    case "status":
                        status = v;
                        break;
                    case "patchedSha":
                        patchedSha = v;
                        break;
                    case "patchedCount":
                        try {
                            patchedCount = Integer.parseInt(v);
                        } catch (NumberFormatException ignored) {
                            patchedCount = 0;
                        }
                        break;
                    default:
                        break;
                }
            }
            return new Meta(baseSha, stockKey, status, patchedSha, patchedCount);
        } catch (IOException ignored) {
            return null;
        }
    }

    static void writeMeta(File metaFile, Meta meta) {
        if (metaFile == null || meta == null) {
            return;
        }
        String content = "baseSha=" + meta.baseSha + "\n"
                + "stockKey=" + meta.stockKey + "\n"
                + "status=" + meta.status + "\n"
                + "patchedSha=" + meta.patchedSha + "\n"
                + "patchedCount=" + meta.patchedCount + "\n";
        try (FileOutputStream out = new FileOutputStream(metaFile)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private static String shortSha(String sha) {
        if (sha == null) {
            return "";
        }
        return sha.length() <= 12 ? sha : sha.substring(0, 12).toLowerCase(Locale.US);
    }
}
