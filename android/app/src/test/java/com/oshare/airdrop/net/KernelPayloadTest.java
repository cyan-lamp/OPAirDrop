package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

public class KernelPayloadTest {
    /** Same shape as what stageKernelAssets writes for the two packs in kernel/packs. */
    static final String TSV = "# id\tboards\tsoc_models\tkernel_glob\tfactory_wonder\tqca\twonder\tprovider\tmac80211\tqca_params\ttitle\n"
            + "canoe\tcanoe\tSM8850\t6.12.*-android16*\treplace\tqca_cld3_peach_v2.canoe.ko\twonder.canoe.ko\t\t\t\tSnapdragon 8 Elite Gen 5\n"
            + "sun\tsun\tSM8750\t6.6.*-android15*\tnone\tqca_cld3_peach_v2.ko\twonder.ko\topairshare_wonder_provider.ko\tmac80211.ko\t\tSnapdragon 8 Elite\n";

    static List<KernelPayload.Pack> packs() {
        return KernelPayload.parse(TSV);
    }

    @Test
    public void parsesRowsAndSkipsJunk() {
        List<KernelPayload.Pack> p = KernelPayload.parse(TSV + "\n#comment\nbroken\trow\n");
        assertEquals(2, p.size());
        KernelPayload.Pack canoe = p.get(0);
        assertEquals("canoe", canoe.id);
        assertEquals(Arrays.asList("canoe"), canoe.boards);
        assertEquals("replace", canoe.factoryWonder);
        assertEquals(Arrays.asList("qca_cld3_peach_v2.canoe.ko", "wonder.canoe.ko"),
                Arrays.asList(canoe.modules().toArray()));
        assertEquals(4, p.get(1).modules().size());
        assertEquals("SM8850 / canoe", canoe.platformLabel());
    }

    @Test
    public void selectsByBoardOrSocAndKernel() {
        List<KernelPayload.Pack> p = packs();
        assertEquals("canoe", KernelPayload.select(p, "canoe", "", "SM8850",
                "6.12.38-android16-5-g844001fb8721-ab14552068-4k").id);
        assertEquals("canoe", KernelPayload.select(p, "", "", "sm8850",
                "6.12.38-android16-5").id);
        assertEquals("sun", KernelPayload.select(p, "sun", "", "",
                "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k").id);
        assertEquals("sun", KernelPayload.select(p, "", "sun", "", "6.6.30-android15-8").id);
        assertEquals("sun", KernelPayload.select(p, "qcom", "", "SM8750", "6.6.30-android15-8").id);
        // Right platform, wrong kernel (an OTA moved the GKI): no pack.
        assertNull(KernelPayload.select(p, "sun", "", "SM8750", "6.6.118-android16-1"));
        assertNull(KernelPayload.select(p, "canoe", "", "SM8850", "6.6.30-android15-8"));
        assertNull(KernelPayload.select(p, "pineapple", "pineapple", "SM8650", "6.1.75-android14-11"));
        assertNull(KernelPayload.select(p, "", "", "", ""));
        assertEquals(1, KernelPayload.platformCandidates(p, "canoe", "", "").size());
        assertTrue(KernelPayload.platformCandidates(p, "pineapple", "", "SM8650").isEmpty());
    }

    @Test
    public void unpacksOnlyTheSelectedPacksModules() {
        KernelPayload.Pack canoe = packs().get(0);
        KernelPayload.Pack sun = packs().get(1);
        assertTrue(KernelPayload.wanted("awdl-stack.sh", canoe));
        assertTrue(KernelPayload.wanted("pack-sun.env", canoe));
        assertTrue(KernelPayload.wanted("qca_cld3_peach_v2.canoe.ko", canoe));
        assertFalse(KernelPayload.wanted("qca_cld3_peach_v2.ko", canoe));
        assertFalse(KernelPayload.wanted("mac80211.ko", canoe));
        assertTrue(KernelPayload.wanted("mac80211.ko", sun));
        assertFalse(KernelPayload.wanted("wonder.canoe.ko", sun));
        assertFalse(KernelPayload.wanted("wonder.ko", null));
        assertTrue(KernelPayload.wanted("awdld", null));
    }

    @Test
    public void globMatchesLikeShellCase() {
        assertTrue(KernelPayload.globToRegex("6.6.*-android15*").matcher("6.6.30-android15-8").matches());
        assertFalse(KernelPayload.globToRegex("6.6.*-android15*").matcher("6.6x30-android15").matches());
        assertTrue(KernelPayload.globToRegex("6.1?.*").matcher("6.12.38").matches());
        assertEquals("SM8850 / canoe, SM8750 / sun", KernelPayload.describePlatforms(packs()));
        assertEquals("6.12.*-android16*, 6.6.*-android15*", KernelPayload.describeKernels(packs()));
    }
}
