package com.oshare.airdrop.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/** 纯 JVM 单元测试：验证白名单双段（__versions + __version_ext_crcs）CRC 同步及越界拒绝逻辑。 */
public class KoCrcSyncTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String VERMAGIC_OURS =
            "6.12.69-android16-6-o-ge45e65e309c0-4k SMP preempt mod_unload modversions aarch64";
    private static final String VERMAGIC_OGKI =
            "6.12.69-android16-6-4k SMP preempt mod_unload modversions aarch64";

    @Test
    public void compatibleVermagicAcceptsBothBaselinesAndRejectsOtherKmi() {
        assertTrue(KoCrcSync.isCompatibleVermagic(VERMAGIC_OURS));
        assertTrue(KoCrcSync.isCompatibleVermagic(VERMAGIC_OGKI));
        assertTrue(KoCrcSync.isCompatibleVermagic(
                "6.12.74-android16-6-g1234abcd-4k SMP preempt mod_unload modversions aarch64"));
        assertFalse(KoCrcSync.isCompatibleVermagic(
                "6.6.118-android15-8-4k SMP preempt mod_unload modversions aarch64"));
        assertFalse(KoCrcSync.isCompatibleVermagic(
                "6.12.69-android16-6-4k SMP preempt mod_unload aarch64"));
        assertFalse(KoCrcSync.isCompatibleVermagic(""));
        assertFalse(KoCrcSync.isCompatibleVermagic(null));
    }

    @Test
    public void patchesWhitelistedSymbolsInBothSectionsAndIsIdempotent() throws Exception {
        Map<String, Long> ours = new LinkedHashMap<>();
        ours.put("module_layout", 0x11223344L);
        ours.put("cnss_get_fw_cap", 0x42d590ceL);
        ours.put("qmi_handle_init", 0xb36d760dL);
        ours.put("ipa_setup_sys_pipe", 0xeba7b8b5L);
        ours.put("wiphy_register", 0xaabbccddL);

        Map<String, Long> stock = new LinkedHashMap<>();
        stock.put("module_layout", 0x11223344L);
        stock.put("cnss_get_fw_cap", 0x537ead95L);
        stock.put("qmi_handle_init", 0xb681c140L);
        stock.put("ipa_setup_sys_pipe", 0x606a7a27L);
        stock.put("wiphy_register", 0xaabbccddL);

        File targetKo = buildSyntheticKo("target.ko", VERMAGIC_OURS, ours);
        File stockKo = buildSyntheticKo("stock.ko", VERMAGIC_OGKI, stock);

        KoCrcSync.SyncResult first = KoCrcSync.syncKoFile(targetKo, stockKo);
        assertEquals(KoCrcSync.Status.PATCHED, first.status);
        assertEquals(3, first.patchedCount);
        assertTrue(first.unwhitelistedSymbols.isEmpty());

        KoCrcSync.ElfKoInfo after = KoCrcSync.parseElfKo(targetKo);
        for (Map.Entry<String, Long> e : stock.entrySet()) {
            assertEquals("mismatch in __versions for " + e.getKey(),
                    e.getValue().longValue(), after.versions.get(e.getKey()).crc);
            assertEquals("mismatch in __version_ext_crcs for " + e.getKey(),
                    e.getValue().longValue(), after.extVersions.get(e.getKey()).crc);
        }

        // 第二次同步应为 ALREADY_MATCHED，不再修改任何字节。
        byte[] snapshot = Files.readAllBytes(targetKo.toPath());
        KoCrcSync.SyncResult second = KoCrcSync.syncKoFile(targetKo, stockKo);
        assertEquals(KoCrcSync.Status.ALREADY_MATCHED, second.status);
        assertEquals(0, second.patchedCount);
        assertArrayEquals(snapshot, Files.readAllBytes(targetKo.toPath()));
    }

    @Test
    public void refusesAnyUnwhitelistedSymbolWithoutModifyingFile() throws Exception {
        Map<String, Long> ours = new LinkedHashMap<>();
        ours.put("module_layout", 0x11223344L);
        ours.put("qmi_handle_init", 0xb36d760dL);
        ours.put("cfg80211_rx_mgmt_khz", 0xdeadbeefL);

        Map<String, Long> stock = new LinkedHashMap<>();
        stock.put("module_layout", 0x11223344L);
        stock.put("qmi_handle_init", 0xb681c140L);
        stock.put("cfg80211_rx_mgmt_khz", 0xfeedfaceL);

        File targetKo = buildSyntheticKo("target_refuse.ko", VERMAGIC_OURS, ours);
        File stockKo = buildSyntheticKo("stock_refuse.ko", VERMAGIC_OGKI, stock);
        byte[] before = Files.readAllBytes(targetKo.toPath());

        KoCrcSync.SyncResult res = KoCrcSync.syncKoFile(targetKo, stockKo);
        assertEquals(KoCrcSync.Status.REFUSED_UNWHITELISTED, res.status);
        assertEquals(0, res.patchedCount);
        assertTrue(res.unwhitelistedSymbols.contains("cfg80211_rx_mgmt_khz"));
        assertArrayEquals("file must not be modified on refusal", before, Files.readAllBytes(targetKo.toPath()));
    }

    @Test
    public void refusesIncompatibleVermagicWithoutModifyingFile() throws Exception {
        Map<String, Long> ours = new LinkedHashMap<>();
        ours.put("qmi_handle_init", 0xb36d760dL);

        Map<String, Long> stock = new LinkedHashMap<>();
        stock.put("qmi_handle_init", 0xb681c140L);

        File targetKo = buildSyntheticKo("target_vm.ko", VERMAGIC_OURS, ours);
        File stockKo = buildSyntheticKo("stock_vm.ko",
                "6.6.118-android15-8-4k SMP preempt mod_unload modversions aarch64", stock);
        byte[] before = Files.readAllBytes(targetKo.toPath());

        KoCrcSync.SyncResult res = KoCrcSync.syncKoFile(targetKo, stockKo);
        assertEquals(KoCrcSync.Status.REFUSED_VERMAGIC, res.status);
        assertArrayEquals(before, Files.readAllBytes(targetKo.toPath()));
    }

    @Test
    public void metaCacheValidatesBaseShaAndDiskSha() throws Exception {
        File dir = tmp.newFolder("kernel");
        File ko = new File(dir, KoCrcSync.QCA_KO_NAME);
        try (FileOutputStream out = new FileOutputStream(ko)) {
            out.write("patched-ko-bytes".getBytes(StandardCharsets.UTF_8));
        }
        String diskSha = DriverSetup.sha256(ko);
        KoCrcSync.writeMeta(new File(dir, KoCrcSync.META_FILE_NAME),
                new KoCrcSync.Meta("base_sha_1", "stock_key_1", "patched", diskSha, 12));

        assertTrue(KoCrcSync.isCachedValidForBase(dir, ko, "base_sha_1"));
        assertFalse(KoCrcSync.isCachedValidForBase(dir, ko, "base_sha_2"));
        assertEquals(diskSha, KoCrcSync.cachedPatchedShaForBase(dir, "base_sha_1"));
        assertEquals("", KoCrcSync.cachedPatchedShaForBase(dir, "base_sha_2"));
    }

    /** 构造最小合法 ELF64 LE AArch64 内核模块（含 .modinfo / __versions / __version_ext_crcs / __version_ext_names）。 */
    private File buildSyntheticKo(String name, String vermagic, Map<String, Long> syms) throws IOException {
        byte[] modinfo = ("vermagic=" + vermagic + "\0license=GPL\0").getBytes(StandardCharsets.UTF_8);

        byte[] versions = new byte[syms.size() * 64];
        ByteBuffer vb = ByteBuffer.wrap(versions).order(ByteOrder.LITTLE_ENDIAN);
        byte[] extCrcs = new byte[syms.size() * 4];
        ByteBuffer cb = ByteBuffer.wrap(extCrcs).order(ByteOrder.LITTLE_ENDIAN);
        ByteArrayOutputStream extNamesOut = new ByteArrayOutputStream();

        int idx = 0;
        for (Map.Entry<String, Long> e : syms.entrySet()) {
            long crc = e.getValue() & 0xFFFFFFFFL;
            vb.putLong(idx * 64, crc);
            byte[] symBytes = e.getKey().getBytes(StandardCharsets.UTF_8);
            System.arraycopy(symBytes, 0, versions, idx * 64 + 8, Math.min(symBytes.length, 55));

            cb.putInt(idx * 4, (int) crc);
            extNamesOut.write(symBytes);
            extNamesOut.write(0);
            idx++;
        }
        byte[] extNames = extNamesOut.toByteArray();

        String[] secNames = {"", ".shstrtab", ".modinfo", "__versions", "__version_ext_crcs", "__version_ext_names"};
        int[] nameOffsets = new int[secNames.length];
        ByteArrayOutputStream shstr = new ByteArrayOutputStream();
        for (int i = 0; i < secNames.length; i++) {
            nameOffsets[i] = shstr.size();
            shstr.write(secNames[i].getBytes(StandardCharsets.UTF_8));
            shstr.write(0);
        }
        byte[] shstrBytes = shstr.toByteArray();

        byte[][] payloads = {new byte[0], shstrBytes, modinfo, versions, extCrcs, extNames};
        long[] offsets = new long[payloads.length];
        long cursor = 64;
        for (int i = 1; i < payloads.length; i++) {
            offsets[i] = cursor;
            cursor += payloads[i].length;
        }
        long shoff = cursor;

        ByteArrayOutputStream elf = new ByteArrayOutputStream();
        byte[] ehdr = new byte[64];
        ehdr[0] = 0x7f;
        ehdr[1] = 'E';
        ehdr[2] = 'L';
        ehdr[3] = 'F';
        ehdr[4] = 2; // ELFCLASS64
        ehdr[5] = 1; // ELFDATA2LSB
        ehdr[6] = 1; // EV_CURRENT
        ByteBuffer hb = ByteBuffer.wrap(ehdr).order(ByteOrder.LITTLE_ENDIAN);
        hb.putShort(16, (short) 1);     // ET_REL
        hb.putShort(18, (short) 183);   // EM_AARCH64
        hb.putInt(20, 1);               // EV_CURRENT
        hb.putLong(40, shoff);          // e_shoff
        hb.putShort(52, (short) 64);    // e_ehsize
        hb.putShort(58, (short) 64);    // e_shentsize
        hb.putShort(60, (short) payloads.length); // e_shnum
        hb.putShort(62, (short) 1);     // e_shstrndx = .shstrtab
        elf.write(ehdr);

        for (int i = 1; i < payloads.length; i++) {
            elf.write(payloads[i]);
        }

        byte[] shdr = new byte[64];
        ByteBuffer sb = ByteBuffer.wrap(shdr).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < payloads.length; i++) {
            for (int j = 0; j < 64; j++) {
                shdr[j] = 0;
            }
            sb.putInt(0, nameOffsets[i]);
            sb.putInt(4, i == 0 ? 0 : (i == 1 ? 3 : 1)); // SHT_NULL / SHT_STRTAB / SHT_PROGBITS
            sb.putLong(24, offsets[i]);
            sb.putLong(32, payloads[i].length);
            elf.write(shdr);
        }

        File out = tmp.newFile(name);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(elf.toByteArray());
        }
        return out;
    }
}
