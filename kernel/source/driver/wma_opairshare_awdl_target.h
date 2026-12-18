/* SPDX-License-Identifier: GPL-2.0-only */
/* Create runs in the ordered bridge worker; stop drains it before delete. */
#include <linux/etherdevice.h>
#include <linux/jiffies.h>
#include <linux/workqueue.h>
#include <cdp_txrx_ctrl.h>
#include <wmi_unified_sta_api.h>
#include <wlan_tdls_public_structs.h>

static inline bool opairshare_pas_fwtype_ok(uint32_t type)
{
	return type == WMI_VDEV_TYPE_NDI ||
	       type == WMI_VDEV_TYPE_AP ||
	       type == WMI_VDEV_TYPE_STA ||
	       type == WMI_VDEV_TYPE_WIFI_PASSTHRU;
}

static char *passthru_awdl_target_mac;
module_param(passthru_awdl_target_mac, charp, 0444);
/* Diagnostic: override the target peer type created by opairshare_target_ensure().
 * -1 = keep WMI_PEER_TYPE_NAN_DATA (current behaviour).
 */
static unsigned int passthru_tx_encap;
module_param(passthru_tx_encap, uint, 0644);
MODULE_PARM_DESC(passthru_tx_encap,
	"TX encap type for passthru target vdev (0=RAW default, 1=NATIVE_WIFI, 2=ETHERNET)");

static int passthru_awdl_target_peer_type = -1;
module_param(passthru_awdl_target_peer_type, int, 0644);
MODULE_PARM_DESC(passthru_awdl_target_peer_type,
	"Diagnostic: peer type for the AWDL target (-1 = NAN_DATA)");
MODULE_PARM_DESC(passthru_awdl_target_mac,
	"Optional single diagnostic NDI target MAC; fixed at module load");
/* Diagnostic: 0=legacy CONN, 1=host AUTH, 2=host+native FW authorize. */
static unsigned int passthru_awdl_target_auth;
bool opairshare_pas_native_rx_enabled(void);
static bool passthru_awdl_raw_rx;
module_param(passthru_awdl_raw_rx, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_raw_rx,
	"Opt-in per-PAS-vdev firmware RAW RX before diagnostic target creation");
static bool passthru_awdl_target_enable;
module_param(passthru_awdl_target_auth, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_target_auth, "Target authorization diagnostic 0..2; not association emulation");
/* Learn the target MAC from the first unicast TCP frame instead of a load-time MAC. */
static bool passthru_awdl_target_auto;
module_param(passthru_awdl_target_auto, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_target_auto,
	"With an empty passthru_awdl_target_mac, learn up to 16 owned NDI peers from unicast TCP or directed ADDBA per radio session");
static unsigned int passthru_awdl_dp_tx;
module_param(passthru_awdl_dp_tx, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_dp_tx,
	"PASSTHRU DP TX mode (0=WMI mgmt, 1=direct single-MSDU DP TX, 2=A-MSDU-packed DP TX)");
static bool passthru_awdl_target_assoc = true;
module_param(passthru_awdl_target_assoc, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_target_assoc,
	"Send WMI_PEER_ASSOC_CMDID + custom A-MPDU size when creating remote NDI AWDL peers");
extern bool passthru_awdl_auto_rate;
static bool passthru_awdl_fw_addba;
module_param(passthru_awdl_fw_addba, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_fw_addba,
	"Opt-in firmware-initiated TX ADDBA (TID 0, win 64) after remote NDI peer assoc");
static unsigned int passthru_awdl_tx_ampdu_size = 256;
module_param(passthru_awdl_tx_ampdu_size, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_tx_ampdu_size,
	"VDEV custom TX A-MPDU aggregation size (1..256, default 256; legacy VHT80 peers stay at 64)");
static unsigned int passthru_awdl_tx_amsdu_size = 4;
module_param(passthru_awdl_tx_amsdu_size, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_tx_amsdu_size,
	"VDEV custom hardware TQM TX A-MSDU subframe count (0=off, 1..8, default 4)");
static int passthru_awdl_amsdu_opt = 0;
module_param(passthru_awdl_amsdu_opt, int, 0644);
MODULE_PARM_DESC(passthru_awdl_amsdu_opt,
	"VDEV AMSDU_AGGREGATION_SIZE_OPTIMIZATION (-1=skip, 0=disable default, 1=enable)");
static unsigned int passthru_awdl_mpdu_density = 4;
module_param(passthru_awdl_mpdu_density, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_mpdu_density,
	"Peer min MPDU start spacing density (0=none, 2=0.5us, 4=2us default, 7=16us)");
static int passthru_awdl_tx_ldpc = 1;
module_param(passthru_awdl_tx_ldpc, int, 0644);
MODULE_PARM_DESC(passthru_awdl_tx_ldpc,
	"WMI_VDEV_PARAM_LDPC (-1=skip, 0=off, 1=on default)");
static int passthru_awdl_tx_sgi = 1;
module_param(passthru_awdl_tx_sgi, int, 0644);
MODULE_PARM_DESC(passthru_awdl_tx_sgi,
	"WMI_VDEV_PARAM_SGI (1=default, -1=auto, or explicit bitmask)");
static int passthru_awdl_autorate_misc = 0;
module_param(passthru_awdl_autorate_misc, int, 0644);
MODULE_PARM_DESC(passthru_awdl_autorate_misc,
	"WMI_VDEV_PARAM_AUTORATE_MISC_CFG (-1=skip, 0=default, or explicit bitmask)");
static int passthru_awdl_txbf = 0;
module_param(passthru_awdl_txbf, int, 0644);
MODULE_PARM_DESC(passthru_awdl_txbf,
	"WMI_VDEV_PARAM_TXBF (-1=skip, 0=off default, or explicit bitmask)");
unsigned int passthru_awdl_tx_he = 3;
module_param(passthru_awdl_tx_he, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_tx_he,
	"TX HE80 mode for remote AWDL peers (0=VHT80, 1=HE80+32BITBA, 2=HE80+32BITBA MCS0-9, 3=auto HE80+32BITBA+1xLTF default, 4=force HE80+32BITBA+1xLTF, 5=auto clean HE80 64-BA+16usPE+1xLTF, 6=auto minimal HE80 64-BA no-1xLTF/PPET)");
static bool passthru_awdl_ba_auto_reneg = true;
module_param(passthru_awdl_ba_auto_reneg, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_ba_auto_reneg,
	"Auto-renegotiate TX BA (DELBA+ADDBA) when sustained unicast TX is unaggregated");
static atomic64_t opairshare_target_full_count = ATOMIC64_INIT(0);
static atomic64_t opairshare_target_evict_count = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_auto_reneg_count = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_rebuild_count = ATOMIC64_INIT(0);
static atomic_t opairshare_tdls_prune_req = ATOMIC_INIT(0);
static atomic_t opairshare_ba_rebuild_req = ATOMIC_INIT(0);
static u8 opairshare_ba_rebuild_mac[ETH_ALEN];
static u8 opairshare_target_id = WLAN_INVALID_VDEV_ID;
static bool opairshare_target_fault, opairshare_target_armed;
static bool opairshare_target_vdev_configured;
static DEFINE_MUTEX(opairshare_target_ensure_mutex);
/* Discovery and an actual upload can use different peers concurrently.
 * The ordered bridge worker reserves/creates; IRQ callbacks only update
 * the matching slot. Slots remain stable until normal Stop drains work. */
#define OPAIRSHARE_TARGET_SLOTS 16
struct opairshare_target_peer {
    u8 mac[ETH_ALEN];
    bool used, created, mapped, ready, associated, deleting, unmapped, delete_response;
    bool he_active;
    bool he_upgrade_tried;
    u8 ba_reneg_consec;
    u16 peer_id;
    int auth_error;
    int assoc_status;
    unsigned long last_used_jiffies;
    unsigned long last_ba_reneg_jiffies;
};
static struct opairshare_target_peer opairshare_targets[OPAIRSHARE_TARGET_SLOTS];
static void opairshare_target_maybe_schedule_he_upgrade(const u8 *mac);

/* Per-MAC HE80 capability cache populated passively from incoming AWDL
 * Action frames (TLV 12 Data Path State, ext_flags bit 0x0100). Allows
 * passthru_awdl_tx_he=3 to negotiate HE80 for Wi-Fi 6+ peers (iPhone 11+)
 * while keeping legacy 802.11ac peers (iPhone XS/XR/X/8/7) on VHT80.
 */
#define OPAIRSHARE_HE_CAP_SLOTS 32
struct opairshare_he_cap_entry {
    u8 mac[ETH_ALEN];
    bool valid;
    bool he_capable;
    unsigned long stamp;
};
static struct opairshare_he_cap_entry opairshare_he_cap_cache[OPAIRSHARE_HE_CAP_SLOTS];
static DEFINE_SPINLOCK(opairshare_he_cap_lock);

void opairshare_awdl_sniff_peer_he(const uint8_t *frame, uint32_t len)
{
    const u8 *ta;
    u32 off;
    bool found = false, he_cap = false, changed = false;
    u16 dflags = 0, ext_flags = 0;
    unsigned long flags, now;
    unsigned int i, oldest = 0;

    /* 24B 802.11 hdr + 16B AWDL action preamble + >=3B TLV header */
    if (!frame || len < 43)
        return;
    if ((frame[0] & 0xfc) != 0xd0 || frame[24] != 0x7f ||
        frame[25] != 0x00 || frame[26] != 0x17 || frame[27] != 0xf2 ||
        frame[28] != 0x08)
        return;
    ta = frame + 10;
    if (!is_valid_ether_addr(ta))
        return;

    for (off = 40; off + 3 <= len; ) {
        u8 kind = frame[off];
        u16 tlen = (u16)frame[off + 1] | ((u16)frame[off + 2] << 8);

        if (tlen > len - off - 3)
            break;
        if (kind == 12) { /* TLV_DATA_PATH_STATE */
            found = true;
            if (tlen >= 2) {
                const u8 *body = frame + off + 3;
                u32 pos = 2;

                dflags = (u16)body[0] | ((u16)body[1] << 8);
                if (dflags & 0x0100) /* country code (3B) */
                    pos += 3;
                if (dflags & 0x0200) /* social channel map (2B) */
                    pos += 2;
                if (dflags & 0x0001) /* infra bssid (6B) + infra channel (2B) */
                    pos += 8;
                if (dflags & 0x0400) /* awdl addr (6B) */
                    pos += 6;
                if (dflags & 0x0002) /* infra addr / peer flags (6B) */
                    pos += 6;
                if ((dflags & 0x0800) && pos + 2 <= tlen) {
                    ext_flags = (u16)body[pos] | ((u16)body[pos + 1] << 8);
                    he_cap = !!(ext_flags & 0x0100);
                }
            }
            break;
        }
        off += 3 + tlen;
    }
    if (!found)
        return;

    now = jiffies;
    spin_lock_irqsave(&opairshare_he_cap_lock, flags);
    for (i = 0; i < OPAIRSHARE_HE_CAP_SLOTS; i++) {
        if (opairshare_he_cap_cache[i].valid &&
            ether_addr_equal(opairshare_he_cap_cache[i].mac, ta)) {
            changed = (opairshare_he_cap_cache[i].he_capable != he_cap);
            opairshare_he_cap_cache[i].he_capable = he_cap;
            opairshare_he_cap_cache[i].stamp = now;
            spin_unlock_irqrestore(&opairshare_he_cap_lock, flags);
            if (changed)
                pr_info_ratelimited("OPAIRSHAREHECAP: mac=%pM flags=0x%04x ext=0x%04x he=%u\n",
                        ta, dflags, ext_flags, he_cap);
            if (he_cap)
                opairshare_target_maybe_schedule_he_upgrade(ta);
            return;
        }
        if (!opairshare_he_cap_cache[i].valid) {
            oldest = i;
            break;
        }
        if (time_before(opairshare_he_cap_cache[i].stamp,
                        opairshare_he_cap_cache[oldest].stamp))
            oldest = i;
    }
    memcpy(opairshare_he_cap_cache[oldest].mac, ta, ETH_ALEN);
    opairshare_he_cap_cache[oldest].valid = true;
    opairshare_he_cap_cache[oldest].he_capable = he_cap;
    opairshare_he_cap_cache[oldest].stamp = now;
    spin_unlock_irqrestore(&opairshare_he_cap_lock, flags);
    pr_info_ratelimited("OPAIRSHAREHECAP: mac=%pM flags=0x%04x ext=0x%04x he=%u\n",
            ta, dflags, ext_flags, he_cap);
    if (he_cap)
        opairshare_target_maybe_schedule_he_upgrade(ta);
}

/* Fallback HE80 capability discovery from received 802.11ax (preamble >= 4)
 * data PPDUs in dp_rx.c, in case an HE80 peer begins bulk RX before its
 * AWDL Action frame TLV 12 is observed.
 */
void opairshare_awdl_note_peer_he(const uint8_t *mac)
{
    unsigned long flags, now;
    unsigned int i, oldest = 0;
    bool already_he = false;

    if (!mac || !is_valid_ether_addr(mac))
        return;

    now = jiffies;
    spin_lock_irqsave(&opairshare_he_cap_lock, flags);
    for (i = 0; i < OPAIRSHARE_HE_CAP_SLOTS; i++) {
        if (opairshare_he_cap_cache[i].valid &&
            ether_addr_equal(opairshare_he_cap_cache[i].mac, mac)) {
            already_he = opairshare_he_cap_cache[i].he_capable;
            opairshare_he_cap_cache[i].he_capable = true;
            opairshare_he_cap_cache[i].stamp = now;
            spin_unlock_irqrestore(&opairshare_he_cap_lock, flags);
            if (!already_he)
                pr_info_ratelimited("OPAIRSHAREHECAP: mac=%pM src=rx_ppdu he=1\n", mac);
            opairshare_target_maybe_schedule_he_upgrade(mac);
            return;
        }
        if (!opairshare_he_cap_cache[i].valid) {
            oldest = i;
            break;
        }
        if (time_before(opairshare_he_cap_cache[i].stamp,
                        opairshare_he_cap_cache[oldest].stamp))
            oldest = i;
    }
    memcpy(opairshare_he_cap_cache[oldest].mac, mac, ETH_ALEN);
    opairshare_he_cap_cache[oldest].valid = true;
    opairshare_he_cap_cache[oldest].he_capable = true;
    opairshare_he_cap_cache[oldest].stamp = now;
    spin_unlock_irqrestore(&opairshare_he_cap_lock, flags);
    pr_info_ratelimited("OPAIRSHAREHECAP: mac=%pM src=rx_ppdu he=1\n", mac);
    opairshare_target_maybe_schedule_he_upgrade(mac);
}

static int opairshare_awdl_peer_he_cap(const u8 *mac)
{
    unsigned long flags;
    unsigned int i;
    int res = -1;

    spin_lock_irqsave(&opairshare_he_cap_lock, flags);
    for (i = 0; i < OPAIRSHARE_HE_CAP_SLOTS; i++) {
        if (opairshare_he_cap_cache[i].valid &&
            ether_addr_equal(opairshare_he_cap_cache[i].mac, mac)) {
            res = opairshare_he_cap_cache[i].he_capable ? 1 : 0;
            break;
        }
    }
    spin_unlock_irqrestore(&opairshare_he_cap_lock, flags);
    return res;
}
static struct opairshare_target_peer *opairshare_target_find(const u8 *mac)
{
    unsigned int i;
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++)
        if (opairshare_targets[i].used && ether_addr_equal(opairshare_targets[i].mac, mac))
            return &opairshare_targets[i];
    return NULL;
}
static DEFINE_SPINLOCK(opairshare_target_lock);
static DECLARE_WAIT_QUEUE_HEAD(opairshare_target_wait);

static int opairshare_target_state_get(char *out, const struct kernel_param *kp)
{
    unsigned long flags;
    unsigned int i, count = 0, peers = 0;
    (void)kp;
    spin_lock_irqsave(&opairshare_target_lock, flags);
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) peers += opairshare_targets[i].used;
    count += scnprintf(out + count, PAGE_SIZE - count,
        "armed=%u fault=%u vdev=%u peers=%u/%u full=%lld evict=%lld ba_reneg=%lld ba_rebuild=%lld tx_he=%u\n",
        opairshare_target_armed, opairshare_target_fault, opairshare_target_id,
        peers, OPAIRSHARE_TARGET_SLOTS,
        (long long)atomic64_read(&opairshare_target_full_count),
        (long long)atomic64_read(&opairshare_target_evict_count),
        (long long)atomic64_read(&opairshare_ba_auto_reneg_count),
        (long long)atomic64_read(&opairshare_ba_rebuild_count),
        READ_ONCE(passthru_awdl_tx_he));
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
        struct opairshare_target_peer *t = &opairshare_targets[i];
        if (!t->used) continue;
        count += scnprintf(out + count, PAGE_SIZE - count,
            "slot=%u mac=%pM created=%u mapped=%u assoc=%u assoc_st=%d he=%u deleting=%u unmapped=%u reply=%u peer=%u auth_error=%d\n",
            i, t->mac, t->created, t->mapped, t->associated, t->assoc_status,
            t->he_active, t->deleting, t->unmapped, t->delete_response,
            t->peer_id, t->auth_error);
    }
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
    return count;
}
static const struct kernel_param_ops opairshare_target_state_ops = { .get = opairshare_target_state_get };
module_param_cb(opairshare_awdl_target_state, &opairshare_target_state_ops, NULL, 0444);

bool opairshare_awdl_target_vdev_match(u8 id)
{
	return READ_ONCE(opairshare_target_armed) && id == READ_ONCE(opairshare_target_id);
}

bool opairshare_awdl_target_match(u8 id, const u8 *mac)
{
	unsigned long flags;
	bool match;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	match = opairshare_target_armed && id == opairshare_target_id && opairshare_target_find(mac);
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	return match;
}

static bool opairshare_awdl_target_dp_ready(u8 id, const u8 *mac)
{
	unsigned long flags;
	struct opairshare_target_peer *t;
	bool ready = false;

	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id == opairshare_target_id) {
		t = opairshare_target_find(mac);
		if (t && t->created && t->mapped && t->ready && !t->deleting &&
		    t->auth_error == 0) {
			if (time_after(jiffies, t->last_used_jiffies + HZ))
				t->last_used_jiffies = jiffies;
			ready = true;
		}
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	return ready;
}

static void opairshare_awdl_target_touch(u8 id, const u8 *mac)
{
	unsigned long flags;
	struct opairshare_target_peer *t;

	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id == opairshare_target_id) {
		t = opairshare_target_find(mac);
		if (t && !t->deleting &&
		    time_after(jiffies, t->last_used_jiffies + HZ))
			t->last_used_jiffies = jiffies;
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
}

void opairshare_awdl_target_map(u8 id, const u8 *mac, u16 peer_id)
{
	unsigned long flags;
    struct opairshare_target_peer *t;
	bool matched = false;
	spin_lock_irqsave(&opairshare_target_lock, flags);
    t = opairshare_target_find(mac);
    if (opairshare_target_armed && id == opairshare_target_id && t && !t->deleting) {
        t->peer_id = peer_id;
        WRITE_ONCE(t->mapped, true);
        matched = true;
    }
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (matched) {
		pr_info("OPAIRSHARETARGET: mapped vdev=%u mac=%pM peer=%u\n", id, mac, peer_id);
		wake_up_all(&opairshare_target_wait);
	}
}

void opairshare_awdl_target_unmap(u8 id, const u8 *mac, u16 peer_id)
{
	unsigned long flags;
    struct opairshare_target_peer *t;
	bool matched = false;
	spin_lock_irqsave(&opairshare_target_lock, flags);
    t = opairshare_target_find(mac);
    if (id == opairshare_target_id && t && t->deleting && (!t->mapped || peer_id == t->peer_id)) {
        WRITE_ONCE(t->unmapped, true);
        matched = true;
    }
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (matched) {
		pr_info("OPAIRSHARETARGET: unmapped vdev=%u mac=%pM peer=%u\n", id, mac, peer_id);
		wake_up_all(&opairshare_target_wait);
	}
}

bool opairshare_awdl_target_delete_reply(u8 id, const u8 *mac)
{
	unsigned long flags;
    struct opairshare_target_peer *t;
	bool matched = false;
	spin_lock_irqsave(&opairshare_target_lock, flags);
    t = opairshare_target_find(mac);
    if (id == opairshare_target_id && t && t->deleting) {
        WRITE_ONCE(t->delete_response, true);
        matched = true;
    }
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (matched) {
		pr_info("OPAIRSHARETARGET: delete response vdev=%u mac=%pM\n", id, mac);
		wake_up_all(&opairshare_target_wait);
	}
	return matched;
}

static int opairshare_target_prepare(tp_wma_handle wma, struct wlan_objmgr_vdev *vdev, u8 id)
{
    struct wlan_objmgr_peer *existing;
    u8 mac[ETH_ALEN];
    unsigned long flags;
    unsigned int i;
    bool fixed = passthru_awdl_target_mac && *passthru_awdl_target_mac;
    if (passthru_awdl_target_auth > 2) return -EINVAL;
    if (READ_ONCE(opairshare_target_fault)) return -EIO;
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++)
        if (READ_ONCE(opairshare_targets[i].created)) return -EBUSY;
    if (!fixed && !passthru_awdl_target_auto) return 0;
    if (fixed) {
        if (!mac_pton(passthru_awdl_target_mac, mac) || !is_valid_ether_addr(mac) ||
            ether_addr_equal(mac, wlan_vdev_mlme_get_macaddr(vdev))) return -EINVAL;
        existing = wlan_objmgr_get_peer_by_mac(wma->psoc, mac, WLAN_MGMT_NB_ID);
        if (existing) {
            wlan_objmgr_peer_release_ref(existing, WLAN_MGMT_NB_ID);
            return -EEXIST;
        }
    }
    spin_lock_irqsave(&opairshare_target_lock, flags);
    memset(opairshare_targets, 0, sizeof(opairshare_targets));
    if (fixed) {
        ether_addr_copy(opairshare_targets[0].mac, mac);
        opairshare_targets[0].used = true;
    }
    opairshare_target_id = id;
    opairshare_target_armed = true;
    opairshare_target_vdev_configured = false;
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
    return 0;
}

bool opairshare_awdl_diag_target_match(const u8 *mac)
{
    unsigned long flags;
    bool match;
    spin_lock_irqsave(&opairshare_target_lock, flags);
    match = opairshare_target_armed && opairshare_target_find(mac);
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
    return match;
}

/* Minimum idle duration before a full-table peer slot may be LRU-evicted.
 * Keeps active transfers and recently-used peers intact during nearby discovery. */
#define OPAIRSHARE_TARGET_EVICT_IDLE_MS 30000
/* On STA+TDLS vdevs, stale/rotated peers sitting in slot 0 can prevent a newly
 * learned second TDLS peer (slot 1) from forming HW TX A-MPDU. Prune any idle
 * TDLS peer (>= 2 s without traffic) before allocating a new slot so the live
 * peer lands cleanly in slot 0. */
#define OPAIRSHARE_TARGET_TDLS_IDLE_MS 2000

static int opairshare_target_stop_peer(tp_wma_handle wma, u8 id,
				       struct opairshare_target_peer *t);

static void opairshare_target_prune_stale_tdls(tp_wma_handle wma, u8 id)
{
    unsigned long flags, now = jiffies;
    unsigned int i;

    if (!wma || id >= wma->max_bssid ||
        wma->interfaces[id].type != WMI_VDEV_TYPE_STA)
        return;

    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
        struct opairshare_target_peer *t;
        u8 stale_mac[ETH_ALEN];
        bool need_stop = false;

        spin_lock_irqsave(&opairshare_target_lock, flags);
        if (!opairshare_target_armed || opairshare_target_fault ||
            id != opairshare_target_id) {
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
            return;
        }
        t = &opairshare_targets[i];
        if (!t->used || t->deleting ||
            !time_after(now, t->last_used_jiffies +
                        msecs_to_jiffies(OPAIRSHARE_TARGET_TDLS_IDLE_MS))) {
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
            continue;
        }
        ether_addr_copy(stale_mac, t->mac);
        if (!t->created) {
            memset(t, 0, sizeof(*t));
            atomic64_inc(&opairshare_target_evict_count);
            pr_info("OPAIRSHARETARGET: pruned stale tdls peer %pM (uncreated) vdev=%u slot=%u\n",
                    stale_mac, id, i);
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
            continue;
        }
        t->deleting = true;
        need_stop = true;
        spin_unlock_irqrestore(&opairshare_target_lock, flags);

        if (need_stop) {
            if (opairshare_target_stop_peer(wma, id, &opairshare_targets[i])) {
                if (!READ_ONCE(opairshare_target_fault)) {
                    spin_lock_irqsave(&opairshare_target_lock, flags);
                    if (opairshare_target_armed && id == opairshare_target_id)
                        opairshare_targets[i].deleting = false;
                    spin_unlock_irqrestore(&opairshare_target_lock, flags);
                }
                pr_warn("OPAIRSHARETARGET: stale tdls prune failed for %pM vdev=%u slot=%u\n",
                        stale_mac, id, i);
                continue;
            }
            spin_lock_irqsave(&opairshare_target_lock, flags);
            if (opairshare_target_armed && !opairshare_target_fault &&
                id == opairshare_target_id) {
                memset(&opairshare_targets[i], 0, sizeof(opairshare_targets[i]));
                atomic64_inc(&opairshare_target_evict_count);
                pr_info("OPAIRSHARETARGET: pruned stale tdls peer %pM vdev=%u slot=%u\n",
                        stale_mac, id, i);
            }
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
        }
    }
}

static void opairshare_target_rebuild_wedged_peer(tp_wma_handle wma, u8 id)
{
    unsigned long flags;
    u8 target_mac[ETH_ALEN];
    unsigned int i;
    int slot = -1;
    bool need_stop = false;

    if (!wma || id >= wma->max_bssid)
        return;

    spin_lock_irqsave(&opairshare_target_lock, flags);
    if (!opairshare_target_armed || opairshare_target_fault ||
        id != opairshare_target_id) {
        spin_unlock_irqrestore(&opairshare_target_lock, flags);
        return;
    }
    ether_addr_copy(target_mac, opairshare_ba_rebuild_mac);
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
        struct opairshare_target_peer *t = &opairshare_targets[i];
        if (!t->used || t->deleting ||
            !ether_addr_equal(t->mac, target_mac))
            continue;
        slot = (int)i;
        if (!t->created) {
            memset(t, 0, sizeof(*t));
            atomic64_inc(&opairshare_ba_rebuild_count);
            pr_info("OPAIRSHAREBAREBUILD: cleared uncreated peer %pM vdev=%u slot=%u\n",
                    target_mac, id, i);
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
            return;
        }
        t->deleting = true;
        need_stop = true;
        break;
    }
    spin_unlock_irqrestore(&opairshare_target_lock, flags);

    if (!need_stop || slot < 0)
        return;

    if (opairshare_target_stop_peer(wma, id, &opairshare_targets[slot])) {
        if (!READ_ONCE(opairshare_target_fault)) {
            spin_lock_irqsave(&opairshare_target_lock, flags);
            if (opairshare_target_armed && id == opairshare_target_id)
                opairshare_targets[slot].deleting = false;
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
        }
        pr_warn("OPAIRSHAREBAREBUILD: stop_peer failed for %pM vdev=%u slot=%u\n",
                target_mac, id, slot);
        return;
    }

    spin_lock_irqsave(&opairshare_target_lock, flags);
    if (opairshare_target_armed && !opairshare_target_fault &&
        id == opairshare_target_id) {
        memset(&opairshare_targets[slot], 0, sizeof(opairshare_targets[slot]));
        atomic64_inc(&opairshare_ba_rebuild_count);
        pr_info("OPAIRSHAREBAREBUILD: rebuilt wedged peer %pM vdev=%u slot=%u\n",
                target_mac, id, slot);
    }
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
}

/* Only called on the ordered bridge queue, from TCP TX or a directed ADDBA.
 * When all slots are occupied, evict the least-recently-used idle peer
 * (>= OPAIRSHARE_TARGET_EVICT_IDLE_MS) via clean FW peer teardown before reuse. */
static void opairshare_target_reserve(tp_wma_handle wma, struct wlan_objmgr_vdev *vdev,
                                u8 id, const u8 *receiver)
{
    struct wlan_objmgr_peer *existing;
    struct opairshare_target_peer *t;
    unsigned long flags, now;
    unsigned long oldest_jiffies = 0;
    unsigned int i;
    int victim = -1;
    bool victim_created = false;
    u8 mac[ETH_ALEN], victim_mac[ETH_ALEN];
    if (!READ_ONCE(passthru_awdl_target_enable) || !READ_ONCE(opairshare_target_armed) ||
        READ_ONCE(opairshare_target_fault) || id != READ_ONCE(opairshare_target_id) ||
        !is_valid_ether_addr(receiver) ||
        ether_addr_equal(receiver, wlan_vdev_mlme_get_macaddr(vdev))) return;
    if (opairshare_awdl_target_match(id, receiver)) return;
    if (!passthru_awdl_target_auto ||
        (passthru_awdl_target_mac && *passthru_awdl_target_mac)) return;
    ether_addr_copy(mac, receiver);
    existing = wlan_objmgr_get_peer_by_mac(wma->psoc, mac, WLAN_MGMT_NB_ID);
    if (existing) {
        wlan_objmgr_peer_release_ref(existing, WLAN_MGMT_NB_ID);
        return;
    }
    opairshare_target_prune_stale_tdls(wma, id);
    now = jiffies;
    spin_lock_irqsave(&opairshare_target_lock, flags);
    if (!opairshare_target_armed || opairshare_target_fault ||
        id != opairshare_target_id) {
        spin_unlock_irqrestore(&opairshare_target_lock, flags);
        return;
    }
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
        t = &opairshare_targets[i];
        if (t->used) continue;
        ether_addr_copy(t->mac, mac);
        t->used = true;
        t->last_used_jiffies = now;
        pr_info("OPAIRSHARETARGET: learned peer %pM vdev=%u slot=%u\n", mac, id, i);
        spin_unlock_irqrestore(&opairshare_target_lock, flags);
        return;
    }
    /* All slots full: pick the least-recently-used slot idle for >= 30s. */
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
        t = &opairshare_targets[i];
        if (!t->used || t->deleting) continue;
        if (!time_after(now, t->last_used_jiffies +
                        msecs_to_jiffies(OPAIRSHARE_TARGET_EVICT_IDLE_MS)))
            continue;
        if (victim < 0 || time_before(t->last_used_jiffies, oldest_jiffies)) {
            victim = (int)i;
            oldest_jiffies = t->last_used_jiffies;
        }
    }
    if (victim < 0) {
        atomic64_inc(&opairshare_target_full_count);
        pr_info_ratelimited("OPAIRSHARETARGET: slots full (%u, all active <30s) dropping learn for %pM vdev=%u\n",
                            OPAIRSHARE_TARGET_SLOTS, mac, id);
        spin_unlock_irqrestore(&opairshare_target_lock, flags);
        return;
    }
    t = &opairshare_targets[victim];
    ether_addr_copy(victim_mac, t->mac);
    victim_created = t->created;
    if (!victim_created) {
        memset(t, 0, sizeof(*t));
        ether_addr_copy(t->mac, mac);
        t->used = true;
        t->last_used_jiffies = now;
        atomic64_inc(&opairshare_target_evict_count);
        pr_info("OPAIRSHARETARGET: evicted idle peer %pM (uncreated) -> learned %pM vdev=%u slot=%d\n",
                victim_mac, mac, id, victim);
        spin_unlock_irqrestore(&opairshare_target_lock, flags);
        return;
    }
    t->deleting = true;
    spin_unlock_irqrestore(&opairshare_target_lock, flags);

    /* Teardown evicted FW peer cleanly in process context outside spinlock. */
    if (opairshare_target_stop_peer(wma, id, &opairshare_targets[victim])) {
        if (!READ_ONCE(opairshare_target_fault)) {
            spin_lock_irqsave(&opairshare_target_lock, flags);
            if (opairshare_target_armed && id == opairshare_target_id)
                opairshare_targets[victim].deleting = false;
            spin_unlock_irqrestore(&opairshare_target_lock, flags);
        }
        pr_warn("OPAIRSHARETARGET: evict teardown failed for %pM vdev=%u slot=%d\n",
                victim_mac, id, victim);
        return;
    }
    spin_lock_irqsave(&opairshare_target_lock, flags);
    if (opairshare_target_armed && !opairshare_target_fault &&
        id == opairshare_target_id) {
        t = &opairshare_targets[victim];
        memset(t, 0, sizeof(*t));
        ether_addr_copy(t->mac, mac);
        t->used = true;
        t->last_used_jiffies = jiffies;
        atomic64_inc(&opairshare_target_evict_count);
        pr_info("OPAIRSHARETARGET: evicted idle peer %pM -> learned %pM vdev=%u slot=%d\n",
                victim_mac, mac, id, victim);
    }
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
}

static int opairshare_target_enable_set(const char *value, const struct kernel_param *kp)
{
	bool enable;
	int rc = kstrtobool(value, &enable);
	if (rc)
		return rc;
	/* Enable once within a session. Disable only after normal owned teardown.
	 * The same radio can supply no-peer then peer controls without hot reload.
	 */
	if (!enable && READ_ONCE(opairshare_target_armed))
		return -EBUSY;
	WRITE_ONCE(*(bool *)kp->arg, enable);
	return 0;
}
static const struct kernel_param_ops opairshare_target_enable_ops = {
	.set = opairshare_target_enable_set, .get = param_get_bool,
};
module_param_cb(passthru_awdl_target_enable, &opairshare_target_enable_ops, &passthru_awdl_target_enable, 0644);

/* Auto mode: the first unicast IPv6/TCP or DMS IPv6/UDP mDNS (5353) AWDL data
 * frame names the peer. Called by the bridge worker with the receiver address
 * of the frame it is about to send. Multicast/broadcast receivers and other
 * traffic are ignored (still sent untargeted).
 */
static bool opairshare_target_frame_is_awdl_v6(const u8 *b)
{
	static const u8 llc[8] = {0xaa, 0xaa, 0x03, 0x00, 0x17, 0xf2, 0x08, 0x00};

	/* b = LLC(8) AWDL data header(8) IPv6 header(first 8 bytes) */
	return !memcmp(b, llc, sizeof(llc)) && b[8] == 0x03 && b[9] == 0x04 &&
	       b[14] == 0x86 && b[15] == 0xdd && (b[16] >> 4) == 6;
}

static bool opairshare_target_frame_is_tcp(const u8 *b)
{
	return opairshare_target_frame_is_awdl_v6(b) && b[22] == 6;
}

static bool opairshare_target_frame_is_mdns_udp(const u8 *b)
{
	/* b[16..56] = IPv6 header (40B), b[56..60] = UDP src_port + dst_port. */
	return opairshare_target_frame_is_awdl_v6(b) && b[22] == 17 &&
	       ((b[58] == 0x14 && b[59] == 0xe9) ||
		(b[56] == 0x14 && b[57] == 0xe9));
}

static void opairshare_target_learn(tp_wma_handle wma, struct opairshare_bridge_item *item,
				    u8 id, const u8 *receiver)
{
	u8 b[60];
	unsigned int avail, need;

	if (receiver[0] & 1)
		return;
	if (opairshare_awdl_target_match(id, receiver))
		return;
	if (item->skb->len < (unsigned int)item->radiotap_len + 26 + 24)
		return;
	avail = item->skb->len - (unsigned int)item->radiotap_len - 26;
	need = min_t(unsigned int, avail, sizeof(b));
	if (skb_copy_bits(item->skb, item->radiotap_len + 26, b, need))
		return;
	if (!opairshare_target_frame_is_tcp(b) &&
	    (need < sizeof(b) || !opairshare_target_frame_is_mdns_udp(b)))
		return;
	opairshare_target_reserve(wma, item->vdev, id, receiver);
}

static void opairshare_target_set_tx_aggr(tp_wma_handle wma, u8 id)
{
	wmi_vdev_set_custom_aggr_size_cmd_fixed_param *cmd;
	wmi_buf_t buf;
	u32 tx_size = READ_ONCE(passthru_awdl_tx_ampdu_size);
	QDF_STATUS status;

	if (!tx_size || tx_size > 256)
		tx_size = 256;
	buf = wmi_buf_alloc(wma->wmi_handle, sizeof(*cmd));
	if (!buf)
		return;
	cmd = (wmi_vdev_set_custom_aggr_size_cmd_fixed_param *)wmi_buf_data(buf);
	qdf_mem_zero(cmd, sizeof(*cmd));
	WMITLV_SET_HDR(&cmd->tlv_header,
		WMITLV_TAG_STRUC_wmi_vdev_set_custom_aggr_size_cmd_fixed_param,
		WMITLV_GET_STRUCT_TLVLEN(
			wmi_vdev_set_custom_aggr_size_cmd_fixed_param));
	cmd->vdev_id = id;
	cmd->tx_aggr_size = tx_size;
	/* Bit 0: disable RX aggr override; aggr_type=0 (A-MPDU). */
	WMI_VDEV_CUSTOM_AGGR_TYPE_SET(cmd->enable_bitmap,
				      WMI_VDEV_CUSTOM_AGGR_TYPE_AMPDU);
	WMI_VDEV_CUSTOM_RX_AGGR_SZ_DIS_SET(cmd->enable_bitmap, 1);
	status = wmi_unified_cmd_send(wma->wmi_handle, buf, sizeof(*cmd),
				      WMI_VDEV_SET_CUSTOM_AGGR_SIZE_CMDID);
	if (QDF_IS_STATUS_ERROR(status))
		wmi_buf_free(buf);
	pr_info("OPAIRSHARETXAGGR: vdev=%u ampdu_size=%u status=%u\n",
		id, tx_size, status);

	{
		u32 amsdu_size = READ_ONCE(passthru_awdl_tx_amsdu_size);
		int amsdu_opt = READ_ONCE(passthru_awdl_amsdu_opt);
		int opt_st = -1;

		if (amsdu_size > 8)
			amsdu_size = 8;
		if (amsdu_size > 0) {
			buf = wmi_buf_alloc(wma->wmi_handle, sizeof(*cmd));
			if (!buf)
				return;
			cmd = (wmi_vdev_set_custom_aggr_size_cmd_fixed_param *)wmi_buf_data(buf);
			qdf_mem_zero(cmd, sizeof(*cmd));
			WMITLV_SET_HDR(&cmd->tlv_header,
				WMITLV_TAG_STRUC_wmi_vdev_set_custom_aggr_size_cmd_fixed_param,
				WMITLV_GET_STRUCT_TLVLEN(
					wmi_vdev_set_custom_aggr_size_cmd_fixed_param));
			cmd->vdev_id = id;
			cmd->tx_aggr_size = amsdu_size;
			WMI_VDEV_CUSTOM_AGGR_TYPE_SET(cmd->enable_bitmap,
						      WMI_VDEV_CUSTOM_AGGR_TYPE_AMSDU);
			WMI_VDEV_CUSTOM_RX_AGGR_SZ_DIS_SET(cmd->enable_bitmap, 1);
			status = wmi_unified_cmd_send(wma->wmi_handle, buf, sizeof(*cmd),
						      WMI_VDEV_SET_CUSTOM_AGGR_SIZE_CMDID);
			if (QDF_IS_STATUS_ERROR(status))
				wmi_buf_free(buf);
			if (amsdu_opt >= 0) {
				opt_st = (int)wma_vdev_set_param(
					wma->wmi_handle, id,
					wmi_vdev_param_amsdu_aggregation_size_optimization,
					amsdu_opt ? 1 : 0);
			}
			pr_info("OPAIRSHARETXAMSDU: vdev=%u amsdu_size=%u status=%u opt=%d opt_st=%d\n",
				id, amsdu_size, status, amsdu_opt, opt_st);
		}
	}
}

static u32 opairshare_target_tx_ba_window(bool he_active)
{
	unsigned int he_mode = READ_ONCE(passthru_awdl_tx_he);
	u32 win;

	/* Legacy VHT80 (802.11ac) and clean 64-bit-BA HE80 (modes 5/6)
	 * cap TX BA window at 64 to match Apple's 64-frame AWDL ADDBA.
	 */
	if (!he_active || he_mode == 5 || he_mode == 6)
		return 64;
	win = READ_ONCE(passthru_awdl_tx_ampdu_size);
	if (win < 64)
		return 64;
	if (win > 256)
		return 256;
	return win;
}

static void opairshare_target_send_assoc_ex(tp_wma_handle wma, u8 id,
					    struct opairshare_target_peer *t,
					    bool is_upgrade)
{
	static const u8 legacy_11a[8] = {12, 18, 24, 36, 48, 72, 96, 108};
	struct peer_assoc_params *assoc;
	QDF_STATUS status;
	unsigned int slot_idx = (unsigned int)(t - opairshare_targets);
	unsigned int i;

	assoc = kzalloc(sizeof(*assoc), GFP_KERNEL);
	if (!assoc)
		return;
	memcpy(assoc->peer_mac, t->mac, ETH_ALEN);
	assoc->vdev_id = id;
	assoc->peer_new_assoc = is_upgrade ? 0 : 1;
	/* Reserve assoc_id=1 for the synthetic STA BSS peer (00:25:00:ff:94:73). */
	assoc->peer_associd = slot_idx + 2;
	assoc->peer_caps = 0x0421;
	assoc->peer_listen_intval = 1;
	assoc->is_wme_set = 1;
	assoc->qos_flag = 1;
	assoc->auth_flag = 1;
	assoc->ht_flag = 1;
	assoc->vht_flag = 1;
	assoc->vht_capable = 1;
	assoc->bw_40 = 1;
	assoc->bw_80 = 1;
	assoc->ldpc_flag = 1;
	assoc->spatial_mux_flag = 1;
	assoc->peer_rate_caps = WMI_RC_HT_FLAG | WMI_RC_CW40_FLAG |
				WMI_RC_SGI_FLAG | WMI_RC_DS_FLAG;
	assoc->peer_ht_caps = 0x018c | 0x0001 | 0x0002 | 0x0020 | 0x0040;
	assoc->peer_max_mpdu = 65535U;
	assoc->peer_mpdu_density = min_t(u32, READ_ONCE(passthru_awdl_mpdu_density), 7U);
	assoc->peer_nss = 2;
	assoc->peer_phymode = WMI_HOST_MODE_11AC_VHT80;
	/* VHT: Max MPDU 11454 (2), RX LDPC (0x10), SGI80 (0x20), Max A-MPDU exp=7 (1MB) */
	assoc->peer_vht_caps = (7U << 23) | 2U | 0x00000010U | 0x00000020U;
	assoc->rx_max_rate = 867;
	assoc->rx_mcs_set = 0xfffa;
	assoc->tx_max_rate = 867;
	assoc->tx_mcs_set = 0xfffa;
	assoc->peer_legacy_rates.num_rates = sizeof(legacy_11a);
	memcpy(assoc->peer_legacy_rates.rates, legacy_11a, sizeof(legacy_11a));
	assoc->peer_ht_rates.num_rates = 16;
	for (i = 0; i < 16; i++)
		assoc->peer_ht_rates.rates[i] = i;
	{
		unsigned int he_mode = READ_ONCE(passthru_awdl_tx_he);
		int peer_he = opairshare_awdl_peer_he_cap(t->mac);
		bool use_he = false;
		bool clean_he = (he_mode == 5 || he_mode == 6);

		if (he_mode == 3 || he_mode == 5 || he_mode == 6)
			use_he = (peer_he == 1);
		else if (he_mode != 0)
			use_he = true;

		t->he_active = use_he;
		if (use_he) {
			uint32_t he_mcs = (he_mode == 2) ? 0xfff5U : 0xfffaU;

			assoc->he_flag = 1;
			assoc->peer_phymode = WMI_HOST_MODE_11AX_HE80;
			if (!clean_he) {
				WMI_HECAP_MAC_32BITBA_SET(assoc->peer_he_cap_macinfo[0], 1);
				WMI_HECAP_MAC_MAXAMPDULEN_EXP_SET(assoc->peer_he_cap_macinfo[0], 3);
			}
			WMI_HECAP_MAC_AMSDUINAMPDU_SET(assoc->peer_he_cap_macinfo[1], 1);
			WMI_HECAP_PHY_CBW_SET(assoc->peer_he_cap_phyinfo, 0x02);
			WMI_HECAP_PHY_LDPC_SET(assoc->peer_he_cap_phyinfo, 1);
			if (he_mode == 3 || he_mode == 4 || he_mode == 5)
				WMI_HECAP_PHY_LTFGIFORHE_SET(assoc->peer_he_cap_phyinfo, 1);
			WMI_HECAP_PHY_4XLTFAND800NSECSGI_SET(assoc->peer_he_cap_phyinfo, 1);
			if (he_mode != 6) {
				WMI_HECAP_PHY_PETHRESPRESENT_SET(assoc->peer_he_cap_phyinfo, 1);
				assoc->peer_ppet.numss_m1 = 1;
				assoc->peer_ppet.ru_bit_mask = 0x07;
				assoc->peer_ppet.ppet16_ppet8_ru3_ru0[0] = 0x38e38U;
				assoc->peer_ppet.ppet16_ppet8_ru3_ru0[1] = 0x38e38U;
			}
			assoc->peer_he_mcs_count = 1;
			assoc->peer_he_rx_mcs_set[0] = he_mcs;
			assoc->peer_he_tx_mcs_set[0] = he_mcs;
			WMI_HEOPS_DEFPE_SET(assoc->peer_he_ops, 4);
			WMI_HEOPS_BSSCOLORDISABLE_SET(assoc->peer_he_ops, 1);
		}
		status = wmi_unified_peer_assoc_send(wma->wmi_handle, assoc);
		kfree(assoc);
		t->assoc_status = (int)status;
		WRITE_ONCE(t->associated, QDF_IS_STATUS_SUCCESS(status));
		pr_info("OPAIRSHARETARGETASSOC: vdev=%u mac=%pM he_mode=%u peer_he=%d use_he=%u status=%u\n",
			id, t->mac, he_mode, peer_he, use_he, status);
	}

	if (READ_ONCE(passthru_awdl_auto_rate) && QDF_IS_STATUS_SUCCESS(status)) {
		QDF_STATUS bw_st, nss_st, phy_st, fr_st;
		u32 peer_phy = t->he_active ? WMI_HOST_MODE_11AX_HE80 :
					      WMI_HOST_MODE_11AC_VHT80;

		/* Per-peer PHY/BW/NSS isolation so VHT80 and HE80 peers
		 * coexist on the same VDEV without stomping each other;
		 * re-assert WMI_FIXED_RATE_NONE after PEER_ASSOC to match
		 * the verified 4a51f76 peak sequence.
		 */
		bw_st = wma_set_peer_param(wma, t->mac, WMI_HOST_PEER_CHWIDTH,
					   2, id);
		nss_st = wma_set_peer_param(wma, t->mac, WMI_HOST_PEER_NSS,
					    2, id);
		phy_st = wma_set_peer_param(wma, t->mac, WMI_HOST_PEER_PHYMODE,
					    peer_phy, id);
		fr_st = wma_vdev_set_param(wma->wmi_handle, id,
					   wmi_vdev_param_fixed_rate,
					   WMI_FIXED_RATE_NONE);
		pr_info("OPAIRSHAREPEERRATE: vdev=%u mac=%pM he=%u phy=%u(st=%u) bw=2(st=%u) nss=2(st=%u) fr=0xff(st=%u)\n",
			id, t->mac, t->he_active, peer_phy, phy_st, bw_st, nss_st, fr_st);
	}

	if (!is_upgrade && wma->interfaces[id].type == WMI_VDEV_TYPE_STA &&
	    QDF_IS_STATUS_SUCCESS(status)) {
		struct tdls_peer_update_state *ps = kzalloc(sizeof(*ps), GFP_KERNEL);
		if (ps) {
			QDF_STATUS tdls_st;

			ps->vdev_id = id;
			memcpy(ps->peer_macaddr, t->mac, ETH_ALEN);
			ps->peer_state = WMI_TDLS_PEER_STATE_CONNECTED;
			tdls_st = wmi_unified_update_tdls_peer_state_cmd(
				wma->wmi_handle, ps, NULL);
			kfree(ps);
			pr_info("OPAIRSHARETDLS: state=CONNECTED vdev=%u mac=%pM status=%u\n",
				id, t->mac, tdls_st);
		}
	}

	if (READ_ONCE(passthru_awdl_fw_addba) && QDF_IS_STATUS_SUCCESS(status)) {
		u32 ba_win = opairshare_target_tx_ba_window(t->he_active);

		if (is_upgrade) {
			struct delba_send_params delba = {
				.vdev_id = id,
				.tidno = 0,
				.initiator = 1,
				.reasoncode = 37,
			};
			struct addba_send_params addba = {
				.vdev_id = id,
				.tidno = 0,
				.buffersize = ba_win,
			};
			QDF_STATUS del_st = wmi_unified_delba_send_cmd_send(
				wma->wmi_handle, t->mac, &delba);
			QDF_STATUS ba_st;

			msleep(10);
			ba_st = wmi_unified_addba_send_cmd_send(
				wma->wmi_handle, t->mac, &addba);
			pr_info("OPAIRSHAREHEUPGRADE: vdev=%u slot=%u mac=%pM delba=%u addba=%u buf=%u he=%u\n",
				id, slot_idx, t->mac, del_st, ba_st, ba_win, t->he_active);
		} else {
			static const uint8_t addba_tids[] = { 0, 5, 6 };
			size_t ti;

			for (ti = 0; ti < ARRAY_SIZE(addba_tids); ti++) {
				struct addba_send_params addba = {
					.vdev_id = id,
					.tidno = addba_tids[ti],
					.buffersize = ba_win,
				};
				QDF_STATUS ba_st = wmi_unified_addba_send_cmd_send(
					wma->wmi_handle, t->mac, &addba);
				pr_info("OPAIRSHAREFWADDBA: vdev=%u mac=%pM tid=%u buf=%u he=%u status=%u\n",
					id, t->mac, addba_tids[ti], ba_win, t->he_active, ba_st);
			}
		}
	}
}

static void opairshare_target_send_assoc(tp_wma_handle wma, u8 id,
					 struct opairshare_target_peer *t)
{
	opairshare_target_send_assoc_ex(wma, id, t, false);
}

static void opairshare_target_configure_vdev_autorate(tp_wma_handle wma, u8 id)
{
	QDF_STATUS r_st, sgi_st;
	int sgi_cfg = READ_ONCE(passthru_awdl_tx_sgi);
	u32 sgi_val = (sgi_cfg >= 0) ? (u32)sgi_cfg : 0x5U;
	int misc_cfg = READ_ONCE(passthru_awdl_autorate_misc);
	int misc_st = -1;
	int ldpc_cfg = READ_ONCE(passthru_awdl_tx_ldpc);
	int ldpc_st = -1;
	int txbf_cfg = READ_ONCE(passthru_awdl_txbf);
	int txbf_st = -1;

	if (!READ_ONCE(passthru_awdl_auto_rate))
		return;
	wma_vdev_set_param(wma->wmi_handle, id, wmi_vdev_param_chwidth, 2);
	wma_vdev_set_param(wma->wmi_handle, id, wmi_vdev_param_nss, 2);
	sgi_st = wma_vdev_set_param(wma->wmi_handle, id,
				    wmi_vdev_param_sgi, sgi_val);
	if (misc_cfg >= 0)
		misc_st = (int)wma_vdev_set_param(
			wma->wmi_handle, id,
			wmi_vdev_param_autorate_misc_cfg, (u32)misc_cfg);
	if (ldpc_cfg >= 0)
		ldpc_st = (int)wma_vdev_set_param(wma->wmi_handle, id,
						  wmi_vdev_param_ldpc,
						  ldpc_cfg ? 1 : 0);
	if (txbf_cfg >= 0)
		txbf_st = (int)wma_vdev_set_param(wma->wmi_handle, id,
						  wmi_vdev_param_txbf,
						  (u32)txbf_cfg);
	r_st = wma_vdev_set_param(wma->wmi_handle, id,
				  wmi_vdev_param_fixed_rate,
				  WMI_FIXED_RATE_NONE);
	pr_info("OPAIRSHAREAUTORATE: vdev=%u chwidth=2 nss=2 sgi=0x%x(st=%u) misc=0x%x(st=%d) ldpc=%d(st=%d) txbf=%d(st=%d) fixed_rate=0xff status=%u\n",
		id, sgi_val, sgi_st, (u32)misc_cfg, misc_st,
		ldpc_cfg, ldpc_st, txbf_cfg, txbf_st, r_st);
}

static int opairshare_target_ensure(tp_wma_handle wma, struct wlan_objmgr_vdev *vdev,
			      u8 id, const u8 *receiver)
{
	void *soc = cds_get_context(QDF_MODULE_ID_SOC);
	QDF_STATUS status;
	struct opairshare_target_peer *t;
	unsigned long flags;
	int rc = 0;

	if (!READ_ONCE(passthru_awdl_target_enable) || !opairshare_awdl_target_match(id, receiver))
		return 0;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	t = (opairshare_target_armed && id == opairshare_target_id) ?
		opairshare_target_find(receiver) : NULL;
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (!t)
		return -ENOENT;
	if (READ_ONCE(opairshare_target_fault))
		return -EIO;
	/* Lockless fast path for already-ready peers (zero mutex overhead on TX/RX). */
	if (READ_ONCE(t->created) && READ_ONCE(t->ready))
		return READ_ONCE(t->auth_error);

	mutex_lock(&opairshare_target_ensure_mutex);
	if (READ_ONCE(opairshare_target_fault)) {
		rc = -EIO;
		goto out_unlock;
	}
	if (READ_ONCE(t->created)) {
		rc = READ_ONCE(t->mapped) ? READ_ONCE(t->auth_error) : -EAGAIN;
		goto out_unlock;
	}
	if (!soc || wma->interfaces[id].vdev != vdev || cds_is_driver_recovering()) {
		rc = -EAGAIN;
		goto out_unlock;
	}
	if (!opairshare_target_vdev_configured) {
		if (passthru_awdl_raw_rx) {
			if (!opairshare_pas_native_rx_enabled() ||
			    wlan_vdev_mlme_get_opmode(vdev) != QDF_PASSTHRU_MODE ||
			    !opairshare_pas_fwtype_ok(wma->interfaces[id].type)) {
				rc = -EOPNOTSUPP;
				goto out_unlock;
			}
			/* Native per-vdev RX format command, not a global PDEV setting.
			 * Queue it before first peer CREATE so target peers inherit RAW
			 * instead of Ethernet default. Run once per VDEV session.
			 */
			status = wma_vdev_set_param(wma->wmi_handle, id,
				wmi_vdev_param_rx_decap_type, htt_cmn_pkt_type_raw);
			pr_info("OPAIRSHARERAWRX: vdev=%u before_create=1 format=%u submit_status=%u\n",
				id, htt_cmn_pkt_type_raw, status);
			if (QDF_IS_STATUS_ERROR(status)) {
				rc = -EIO;
				goto out_unlock;
			}
		}
		if (passthru_awdl_raw_rx || READ_ONCE(passthru_tx_encap)) {
			uint32_t tx_encap = READ_ONCE(passthru_tx_encap);
			cdp_config_param_type cdp_val = {0};
			QDF_STATUS dp_st;

			if (tx_encap > htt_cmn_pkt_type_ethernet)
				tx_encap = htt_cmn_pkt_type_raw;
			status = wma_vdev_set_param(wma->wmi_handle, id,
				wmi_vdev_param_tx_encap_type, tx_encap);
			cdp_val.cdp_vdev_param_tx_encap = tx_encap;
			dp_st = cdp_txrx_set_vdev_param(soc, id,
				CDP_TX_ENCAP_TYPE, cdp_val);
			pr_info("OPAIRSHARERAWTX: vdev=%u before_create=1 format=%u submit_status=%u dp_status=%u\n",
				id, tx_encap, status, dp_st);
		}
		if (READ_ONCE(passthru_awdl_target_assoc)) {
			opairshare_target_set_tx_aggr(wma, id);
			opairshare_target_configure_vdev_autorate(wma, id);
		}
		opairshare_target_vdev_configured = true;
	}
	{
		enum wmi_peer_type ptype;

		if (READ_ONCE(passthru_awdl_target_peer_type) >= 0)
			ptype = (enum wmi_peer_type)READ_ONCE(passthru_awdl_target_peer_type);
		else if (wma->interfaces[id].type == WMI_VDEV_TYPE_NDI)
			ptype = WMI_PEER_TYPE_NAN_DATA;
		else if (wma->interfaces[id].type == WMI_VDEV_TYPE_STA)
			ptype = WMI_PEER_TYPE_TDLS;
		else
			ptype = WMI_PEER_TYPE_DEFAULT;

		status = wma_create_peer(wma, t->mac, NULL, ptype, id, NULL, false);
		pr_info("OPAIRSHARETARGET: create vdev=%u mac=%pM ptype=%u status=%u\n",
			id, t->mac, ptype, status);
		if (QDF_IS_STATUS_SUCCESS(status) && ptype == WMI_PEER_TYPE_TDLS) {
			struct tdls_peer_update_state *ps = kzalloc(sizeof(*ps), GFP_KERNEL);
			if (ps) {
				QDF_STATUS tdls_st;

				ps->vdev_id = id;
				memcpy(ps->peer_macaddr, t->mac, ETH_ALEN);
				ps->peer_state = WMI_TDLS_PEER_STATE_PEERING;
				tdls_st = wmi_unified_update_tdls_peer_state_cmd(
					wma->wmi_handle, ps, NULL);
				kfree(ps);
				pr_info("OPAIRSHARETDLS: state=PEERING vdev=%u mac=%pM status=%u\n",
					id, t->mac, tdls_st);
			}
		}
	}
	if (QDF_IS_STATUS_ERROR(status)) {
		/* Creation may have partially initialized DP/FW. Do not retry
		 * or delete a peer whose ownership was never confirmed.
		 */
		WRITE_ONCE(opairshare_target_fault, true);
		rc = -EIO;
		goto out_unlock;
	}
	WRITE_ONCE(t->created, true);
	if (!cdp_find_peer_exist_on_vdev(soc, id, t->mac) ||
	    !wait_event_timeout(opairshare_target_wait, READ_ONCE(t->mapped),
				msecs_to_jiffies(2000))) {
		WRITE_ONCE(opairshare_target_fault, true);
		pr_err("OPAIRSHARETARGET: missing host peer or FW MAP vdev=%u; quarantine\n", id);
		rc = -ETIMEDOUT;
		goto out_unlock;
	}
	/* Same host state transition as wma_add_sta_ndi_mode. */
	{
		unsigned int auth_mode = READ_ONCE(passthru_awdl_target_auth);

		status = cdp_peer_state_update(soc, t->mac,
			auth_mode ? OL_TXRX_PEER_STATE_AUTH : OL_TXRX_PEER_STATE_CONN);
		pr_info("OPAIRSHARETARGETAUTH: vdev=%u mode=%u host_status=%u\n",
			id, auth_mode, status);
		if (QDF_IS_STATUS_ERROR(status)) {
			WRITE_ONCE(t->auth_error, -EIO);
			rc = -EIO;
			goto out_unlock;
		}
		if (auth_mode == 2) {
		/* Exact native hdd_change_peer_state -> SME -> WMA operation.
		 * This return is submission status, not a firmware ACK event.
		 */
		status = wma_set_peer_param(wma, t->mac,
			WMI_HOST_PEER_AUTHORIZE, 1, id);
		pr_info("OPAIRSHARETARGETAUTH: vdev=%u fw_submit_status=%u\n", id, status);
			if (QDF_IS_STATUS_ERROR(status)) {
				WRITE_ONCE(t->auth_error, -EIO);
				rc = -EIO;
				goto out_unlock;
			}
		}
	}
	if (READ_ONCE(passthru_awdl_target_assoc))
		opairshare_target_send_assoc(wma, id, t);
	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id == opairshare_target_id && t->used && t->created && t->mapped &&
	    !t->deleting && t->auth_error == 0)
		WRITE_ONCE(t->ready, true);
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (READ_ONCE(t->ready) && !READ_ONCE(t->he_active) &&
	    opairshare_awdl_peer_he_cap(t->mac) == 1)
		opairshare_target_maybe_schedule_he_upgrade(t->mac);
out_unlock:
	mutex_unlock(&opairshare_target_ensure_mutex);
	return rc;
}

static int opairshare_target_stop_peer(tp_wma_handle wma, u8 id, struct opairshare_target_peer *t)
{
	QDF_STATUS status;
	unsigned long flags;
	bool sync_delete;
	if (READ_ONCE(opairshare_target_fault))
		return -EIO;
	if (!READ_ONCE(t->created)) return 0;
	if (!wma || id != READ_ONCE(opairshare_target_id) || id >= wma->max_bssid ||
	    !opairshare_pas_fwtype_ok(wma->interfaces[id].type))
		return -EINVAL;
	sync_delete = wmi_service_enabled(wma->wmi_handle, wmi_service_sync_delete_cmds);
	spin_lock_irqsave(&opairshare_target_lock, flags);
	t->deleting = true;
	t->unmapped = t->delete_response = false;
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (wma->interfaces[id].type == WMI_VDEV_TYPE_STA) {
		struct tdls_peer_update_state *ps = kzalloc(sizeof(*ps), GFP_KERNEL);
		if (ps) {
			ps->vdev_id = id;
			memcpy(ps->peer_macaddr, t->mac, ETH_ALEN);
			ps->peer_state = WMI_TDLS_PEER_STATE_TEARDOWN;
			wmi_unified_update_tdls_peer_state_cmd(
				wma->wmi_handle, ps, NULL);
			kfree(ps);
		}
	}
	status = wma_remove_peer(wma, t->mac, id, false);
	pr_info("OPAIRSHARETARGET: delete vdev=%u mac=%pM status=%u\n", id, t->mac, status);
	/* Native delete can detach the host object even if FW command failed.
	 * Prevent a second delete and keep bridge resources on such failure.
	 */
	WRITE_ONCE(t->created, false);
	if (QDF_IS_STATUS_ERROR(status)) {
		WRITE_ONCE(opairshare_target_fault, true);
		return -EIO;
	}
	if (!wait_event_timeout(opairshare_target_wait,
		READ_ONCE(t->unmapped) &&
		(!sync_delete || READ_ONCE(t->delete_response)),
		msecs_to_jiffies(2000))) {
		WRITE_ONCE(opairshare_target_fault, true);
		pr_err("OPAIRSHARETARGET: pending FW UNMAP/delete response vdev=%u; quarantine\n", id);
		return -ETIMEDOUT;
	}

	return 0;
}


static int opairshare_fw_addba_trigger_set(const char *val, const struct kernel_param *kp)
{
	unsigned int slot = 0, tid = 0, start_slot = 0, end_slot = 0, s;
	unsigned long flags;
	u8 id = 0;
	u8 filter_mac[ETH_ALEN];
	bool has_mac = false, is_all = false;
	u8 macs[OPAIRSHARE_TARGET_SLOTS][ETH_ALEN];
	u8 slots[OPAIRSHARE_TARGET_SLOTS];
	bool he_flags[OPAIRSHARE_TARGET_SLOTS];
	unsigned int count = 0, i;
	tp_wma_handle wma;
	QDF_STATUS st = QDF_STATUS_SUCCESS;

	(void)kp;
	if (!strncmp(val, "all", 3)) {
		is_all = true;
		tid = 5;
		if (val[3] == ':' && kstrtouint(val + 4, 0, &tid))
			return -EINVAL;
		if (tid > 7)
			return -EINVAL;
		start_slot = 0;
		end_slot = OPAIRSHARE_TARGET_SLOTS;
	} else if (strlen(val) >= 17 && val[2] == ':' && val[5] == ':' &&
		   val[8] == ':' && val[11] == ':' && val[14] == ':' &&
		   mac_pton(val, filter_mac)) {
		has_mac = true;
		tid = 0;
		if (val[17] == ':' && kstrtouint(val + 18, 0, &tid))
			return -EINVAL;
		if (tid > 7)
			return -EINVAL;
		start_slot = 0;
		end_slot = OPAIRSHARE_TARGET_SLOTS;
	} else {
		if (sscanf(val, "%u:%u", &slot, &tid) < 1 ||
		    slot >= OPAIRSHARE_TARGET_SLOTS || tid > 7)
			return -EINVAL;
		start_slot = slot;
		end_slot = slot + 1;
	}
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle)
		return -ENODEV;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	id = opairshare_target_id;
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id < wma->max_bssid) {
		unsigned long active_cutoff = jiffies - msecs_to_jiffies(15000);

		for (s = start_slot; s < end_slot; s++) {
			if (!opairshare_targets[s].used ||
			    !opairshare_targets[s].created ||
			    !opairshare_targets[s].mapped ||
			    opairshare_targets[s].deleting)
				continue;
			if (has_mac && !ether_addr_equal(opairshare_targets[s].mac, filter_mac))
				continue;
			if (is_all && time_before(opairshare_targets[s].last_used_jiffies, active_cutoff))
				continue;
			ether_addr_copy(macs[count], opairshare_targets[s].mac);
			slots[count] = s;
			he_flags[count] = opairshare_targets[s].he_active;
			count++;
		}
		/* Fallback for 'all' if no peer was active within 15 s. */
		if (is_all && !count) {
			for (s = start_slot; s < end_slot; s++) {
				if (opairshare_targets[s].used &&
				    opairshare_targets[s].created &&
				    opairshare_targets[s].mapped &&
				    !opairshare_targets[s].deleting) {
					ether_addr_copy(macs[count], opairshare_targets[s].mac);
					slots[count] = s;
					he_flags[count] = opairshare_targets[s].he_active;
					count++;
				}
			}
		}
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (!count)
		return -ENOENT;
	for (i = 0; i < count; i++) {
		u32 ba_win = opairshare_target_tx_ba_window(he_flags[i]);
		struct delba_send_params delba = {
			.vdev_id = id,
			.tidno = tid,
			.initiator = 1,
			.reasoncode = 37,
		};
		struct addba_send_params addba = {
			.vdev_id = id,
			.tidno = tid,
			.buffersize = ba_win,
		};
		QDF_STATUS del_st = wmi_unified_delba_send_cmd_send(
			wma->wmi_handle, macs[i], &delba);
		pr_info("OPAIRSHAREFWDELBA: vdev=%u slot=%u mac=%pM tid=%u status=%u\n",
			id, slots[i], macs[i], tid, del_st);
		msleep(10);
		st = wmi_unified_addba_send_cmd_send(wma->wmi_handle, macs[i], &addba);
		pr_info("OPAIRSHAREFWADDBA: vdev=%u slot=%u mac=%pM tid=%u buf=%u he=%u status=%u\n",
			id, slots[i], macs[i], tid, ba_win, he_flags[i], st);
	}
	return QDF_IS_STATUS_ERROR(st) ? -EIO : 0;
}

static const struct kernel_param_ops opairshare_fw_addba_trigger_ops = {
	.set = opairshare_fw_addba_trigger_set,
};
module_param_cb(passthru_awdl_fw_addba_trigger, &opairshare_fw_addba_trigger_ops, NULL, 0200);
MODULE_PARM_DESC(passthru_awdl_fw_addba_trigger,
	"Write <slot>[:<tid>] or all[:<tid>] to renegotiate TX BA (DELBA + ADDBA buf=64)");

static int opairshare_tid_addba_install_set(const char *val, const struct kernel_param *kp)
{
	unsigned int slot = 0;
	unsigned long flags;
	u8 id, mac[ETH_ALEN];
	bool ok = false;
	tp_wma_handle wma;
	wmi_buf_t buf;
	wmi_peer_tid_addba_cmd_fixed_param *cmd;
	QDF_STATUS st;

	(void)kp;
	if (kstrtouint(val, 0, &slot) || slot >= OPAIRSHARE_TARGET_SLOTS)
		return -EINVAL;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle)
		return -ENODEV;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	id = opairshare_target_id;
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id < wma->max_bssid && opairshare_targets[slot].used &&
	    opairshare_targets[slot].created && opairshare_targets[slot].mapped &&
	    !opairshare_targets[slot].deleting) {
		ether_addr_copy(mac, opairshare_targets[slot].mac);
		ok = true;
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (!ok)
		return -ENOENT;
	buf = wmi_buf_alloc(wma->wmi_handle, sizeof(*cmd));
	if (!buf)
		return -ENOMEM;
	cmd = (wmi_peer_tid_addba_cmd_fixed_param *)wmi_buf_data(buf);
	qdf_mem_zero(cmd, sizeof(*cmd));
	WMITLV_SET_HDR(&cmd->tlv_header,
		       WMITLV_TAG_STRUC_wmi_peer_tid_addba_cmd_fixed_param,
		       WMITLV_GET_STRUCT_TLVLEN(wmi_peer_tid_addba_cmd_fixed_param));
	WMI_CHAR_ARRAY_TO_MAC_ADDR(mac, &cmd->peer_macaddr);
	cmd->vdev_id = id;
	cmd->tid = 0;
	cmd->initiator = 1;
	cmd->window_size = 64;
	cmd->ssn = 0;
	cmd->timeout = 0;
	cmd->policy = 0;
	st = wmi_unified_cmd_send(wma->wmi_handle, buf, sizeof(*cmd),
				  WMI_PEER_TID_ADDBA_CMDID);
	if (QDF_IS_STATUS_ERROR(st))
		wmi_buf_free(buf);
	pr_info("OPAIRSHARETIDADDBA: vdev=%u slot=%u mac=%pM tid=0 init=1 win=64 ssn=0 status=%u\n",
		id, slot, mac, st);
	return QDF_IS_STATUS_ERROR(st) ? -EIO : 0;
}

static const struct kernel_param_ops opairshare_tid_addba_install_ops = {
	.set = opairshare_tid_addba_install_set,
};
module_param_cb(passthru_awdl_tid_addba_install, &opairshare_tid_addba_install_ops, NULL, 0200);
MODULE_PARM_DESC(passthru_awdl_tid_addba_install,
	"Diagnostic: write peer slot (0..15) to send WMI_PEER_TID_ADDBA_CMDID(tid=0, win=64)");

static int opairshare_raw_vdev_param_set(const char *val, const struct kernel_param *kp)
{
	unsigned int pid = 0, pval = 0;
	unsigned long flags;
	u8 id;
	bool ok = false;
	tp_wma_handle wma;
	wmi_buf_t buf;
	wmi_vdev_set_param_cmd_fixed_param *cmd;
	QDF_STATUS st;

	(void)kp;
	if (sscanf(val, "%i %i", (int *)&pid, (int *)&pval) != 2)
		return -EINVAL;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle)
		return -ENODEV;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	id = opairshare_target_id;
	if (opairshare_target_armed && id < wma->max_bssid)
		ok = true;
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (!ok)
		return -ENOENT;
	buf = wmi_buf_alloc(wma->wmi_handle, sizeof(*cmd));
	if (!buf)
		return -ENOMEM;
	cmd = (wmi_vdev_set_param_cmd_fixed_param *)wmi_buf_data(buf);
	qdf_mem_zero(cmd, sizeof(*cmd));
	WMITLV_SET_HDR(&cmd->tlv_header,
		       WMITLV_TAG_STRUC_wmi_vdev_set_param_cmd_fixed_param,
		       WMITLV_GET_STRUCT_TLVLEN(wmi_vdev_set_param_cmd_fixed_param));
	cmd->vdev_id = id;
	cmd->param_id = pid;
	cmd->param_value = pval;
	st = wmi_unified_cmd_send(wma->wmi_handle, buf, sizeof(*cmd),
				  WMI_VDEV_SET_PARAM_CMDID);
	if (QDF_IS_STATUS_ERROR(st))
		wmi_buf_free(buf);
	pr_info("OPAIRSHAREVDEVPARAM: vdev=%u param=0x%x val=0x%x status=%u\n",
		id, pid, pval, st);
	return QDF_IS_STATUS_ERROR(st) ? -EIO : 0;
}

static const struct kernel_param_ops opairshare_raw_vdev_param_ops = {
	.set = opairshare_raw_vdev_param_set,
};
module_param_cb(passthru_awdl_vdev_param, &opairshare_raw_vdev_param_ops, NULL, 0200);
MODULE_PARM_DESC(passthru_awdl_vdev_param,
	"Diagnostic: write '<param_id> <val>' to send WMI_VDEV_SET_PARAM_CMDID on PAS vdev");

static int opairshare_raw_peer_param_set(const char *val, const struct kernel_param *kp)
{
	unsigned int slot = 0, pid = 0, pval = 0;
	unsigned long flags;
	u8 id, mac[ETH_ALEN];
	bool ok = false;
	tp_wma_handle wma;
	wmi_buf_t buf;
	wmi_peer_set_param_cmd_fixed_param *cmd;
	QDF_STATUS st;

	(void)kp;
	if (sscanf(val, "%u %i %i", &slot, (int *)&pid, (int *)&pval) != 3 ||
	    slot >= OPAIRSHARE_TARGET_SLOTS)
		return -EINVAL;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle)
		return -ENODEV;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	id = opairshare_target_id;
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id < wma->max_bssid && opairshare_targets[slot].used &&
	    opairshare_targets[slot].created && opairshare_targets[slot].mapped &&
	    !opairshare_targets[slot].deleting) {
		ether_addr_copy(mac, opairshare_targets[slot].mac);
		ok = true;
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (!ok)
		return -ENOENT;
	buf = wmi_buf_alloc(wma->wmi_handle, sizeof(*cmd));
	if (!buf)
		return -ENOMEM;
	cmd = (wmi_peer_set_param_cmd_fixed_param *)wmi_buf_data(buf);
	qdf_mem_zero(cmd, sizeof(*cmd));
	WMITLV_SET_HDR(&cmd->tlv_header,
		       WMITLV_TAG_STRUC_wmi_peer_set_param_cmd_fixed_param,
		       WMITLV_GET_STRUCT_TLVLEN(wmi_peer_set_param_cmd_fixed_param));
	cmd->vdev_id = id;
	WMI_CHAR_ARRAY_TO_MAC_ADDR(mac, &cmd->peer_macaddr);
	cmd->param_id = pid;
	cmd->param_value = pval;
	st = wmi_unified_cmd_send(wma->wmi_handle, buf, sizeof(*cmd),
				  WMI_PEER_SET_PARAM_CMDID);
	if (QDF_IS_STATUS_ERROR(st))
		wmi_buf_free(buf);
	pr_info("OPAIRSHAREPEERPARAM: vdev=%u slot=%u mac=%pM param=0x%x val=0x%x status=%u\n",
		id, slot, mac, pid, pval, st);
	return QDF_IS_STATUS_ERROR(st) ? -EIO : 0;
}

static const struct kernel_param_ops opairshare_raw_peer_param_ops = {
	.set = opairshare_raw_peer_param_set,
};
module_param_cb(passthru_awdl_peer_param, &opairshare_raw_peer_param_ops, NULL, 0200);
MODULE_PARM_DESC(passthru_awdl_peer_param,
	"Diagnostic: write '<slot> <param_id> <val>' to send WMI_PEER_SET_PARAM_CMDID");

static bool opairshare_ba_reneg_pending;
static u8 opairshare_ba_reneg_vdev;
static u8 opairshare_ba_reneg_tid;
static unsigned int opairshare_ba_reneg_slot;
static u8 opairshare_ba_reneg_mac[ETH_ALEN];

static void opairshare_ba_reneg_work_fn(struct work_struct *work)
{
	unsigned long flags;
	u8 id, tid, mac[ETH_ALEN];
	unsigned int slot;
	bool active = false;
	bool he_active = false;
	tp_wma_handle wma;

	(void)work;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_ba_reneg_pending && opairshare_target_armed &&
	    !opairshare_target_fault &&
	    opairshare_ba_reneg_vdev == opairshare_target_id) {
		id = opairshare_ba_reneg_vdev;
		tid = opairshare_ba_reneg_tid;
		slot = opairshare_ba_reneg_slot;
		ether_addr_copy(mac, opairshare_ba_reneg_mac);
		if (slot < OPAIRSHARE_TARGET_SLOTS &&
		    opairshare_targets[slot].used &&
		    opairshare_targets[slot].created &&
		    opairshare_targets[slot].mapped &&
		    !opairshare_targets[slot].deleting &&
		    ether_addr_equal(opairshare_targets[slot].mac, mac)) {
			he_active = opairshare_targets[slot].he_active;
			active = true;
		}
	}
	opairshare_ba_reneg_pending = false;
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (!active)
		return;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle || id >= wma->max_bssid ||
	    cds_is_driver_recovering())
		return;
	{
		struct delba_send_params delba = {
			.vdev_id = id,
			.tidno = tid,
			.initiator = 1,
			.reasoncode = 37,
		};
		u32 ba_win = opairshare_target_tx_ba_window(he_active);
		struct addba_send_params addba = {
			.vdev_id = id,
			.tidno = tid,
			.buffersize = ba_win,
		};
		QDF_STATUS del_st = wmi_unified_delba_send_cmd_send(
			wma->wmi_handle, mac, &delba);
		QDF_STATUS add_st = QDF_STATUS_E_ABORTED;
		bool still_valid = false;

		msleep(10);
		spin_lock_irqsave(&opairshare_target_lock, flags);
		if (opairshare_target_armed && !opairshare_target_fault &&
		    id == opairshare_target_id &&
		    slot < OPAIRSHARE_TARGET_SLOTS &&
		    opairshare_targets[slot].used &&
		    opairshare_targets[slot].created &&
		    opairshare_targets[slot].mapped &&
		    !opairshare_targets[slot].deleting &&
		    ether_addr_equal(opairshare_targets[slot].mac, mac))
			still_valid = true;
		spin_unlock_irqrestore(&opairshare_target_lock, flags);
		if (!still_valid || cds_is_driver_recovering())
			return;
		add_st = wmi_unified_addba_send_cmd_send(
			wma->wmi_handle, mac, &addba);
		atomic64_inc(&opairshare_ba_auto_reneg_count);
		/* If a stale TDLS peer occupies another slot, request async pruning on
		 * the ordered bridge worker so the active peer can recover TX A-MPDU. */
		if (slot > 0)
			atomic_set(&opairshare_tdls_prune_req, 1);
		pr_info("OPAIRSHAREBARENEG: vdev=%u slot=%u mac=%pM tid=%u buf=%u he=%u delba=%u addba=%u\n",
			id, slot, mac, tid, ba_win, he_active, del_st, add_st);
	}
}
static DECLARE_WORK(opairshare_ba_reneg_work, opairshare_ba_reneg_work_fn);

void opairshare_awdl_ba_reneg_kick(uint16_t peer_id, uint8_t tid)
{
	unsigned long flags, now = jiffies;
	unsigned int i;
	bool sched = false;

	if (!READ_ONCE(passthru_awdl_ba_auto_reneg) ||
	    !READ_ONCE(passthru_awdl_fw_addba) || tid > 7)
		return;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_target_armed && !opairshare_target_fault &&
	    !opairshare_ba_reneg_pending) {
		for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
			struct opairshare_target_peer *t = &opairshare_targets[i];
			if (!t->used || !t->created || !t->mapped ||
			    t->deleting || t->peer_id != peer_id)
				continue;
			if (t->last_ba_reneg_jiffies &&
			    time_before(now, t->last_ba_reneg_jiffies +
					msecs_to_jiffies(10000)))
				break;
			if (t->last_ba_reneg_jiffies &&
			    time_after(now, t->last_ba_reneg_jiffies +
				       msecs_to_jiffies(30000)))
				t->ba_reneg_consec = 0;
			t->last_ba_reneg_jiffies = now;
			t->ba_reneg_consec++;
			if (t->ba_reneg_consec >= 3) {
				t->ba_reneg_consec = 0;
				ether_addr_copy(opairshare_ba_rebuild_mac, t->mac);
				atomic_set(&opairshare_ba_rebuild_req, 1);
				pr_info("OPAIRSHAREBARENEG: escalating wedged peer %pM vdev=%u slot=%u to rebuild\n",
					t->mac, opairshare_target_id, i);
				break;
			}
			opairshare_ba_reneg_vdev = opairshare_target_id;
			opairshare_ba_reneg_tid = tid;
			opairshare_ba_reneg_slot = i;
			ether_addr_copy(opairshare_ba_reneg_mac, t->mac);
			opairshare_ba_reneg_pending = true;
			sched = true;
			break;
		}
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (sched)
		schedule_work(&opairshare_ba_reneg_work);
}

static void opairshare_awdl_ba_reneg_kick_mac(u8 id, const u8 *mac, uint8_t tid)
{
	unsigned long flags, now = jiffies;
	struct opairshare_target_peer *t;
	bool sched = false;

	if (!READ_ONCE(passthru_awdl_ba_auto_reneg) ||
	    !READ_ONCE(passthru_awdl_fw_addba) || tid > 7)
		return;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_target_armed && !opairshare_target_fault &&
	    id == opairshare_target_id && !opairshare_ba_reneg_pending) {
		t = opairshare_target_find(mac);
		if (t && t->created && t->mapped && !t->deleting &&
		    (!t->last_ba_reneg_jiffies ||
		     !time_before(now, t->last_ba_reneg_jiffies +
				       msecs_to_jiffies(2000)))) {
			t->last_ba_reneg_jiffies = now;
			opairshare_ba_reneg_vdev = id;
			opairshare_ba_reneg_tid = tid;
			opairshare_ba_reneg_slot = (unsigned int)(t - opairshare_targets);
			ether_addr_copy(opairshare_ba_reneg_mac, t->mac);
			opairshare_ba_reneg_pending = true;
			sched = true;
		}
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (sched)
		schedule_work(&opairshare_ba_reneg_work);
}

static void opairshare_he_upgrade_work_fn(struct work_struct *work)
{
	unsigned int i;
	unsigned long flags;
	u8 id;
	tp_wma_handle wma;

	(void)work;
	if (!READ_ONCE(passthru_awdl_target_assoc) ||
	    READ_ONCE(passthru_awdl_tx_he) == 0)
		return;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle || cds_is_driver_recovering())
		return;

	mutex_lock(&opairshare_target_ensure_mutex);
	if (!READ_ONCE(opairshare_target_armed) ||
	    READ_ONCE(opairshare_target_fault)) {
		mutex_unlock(&opairshare_target_ensure_mutex);
		return;
	}
	id = READ_ONCE(opairshare_target_id);
	if (id >= wma->max_bssid) {
		mutex_unlock(&opairshare_target_ensure_mutex);
		return;
	}
	for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
		struct opairshare_target_peer *t = &opairshare_targets[i];
		bool do_upgrade = false;

		spin_lock_irqsave(&opairshare_target_lock, flags);
		if (opairshare_target_armed && !opairshare_target_fault &&
		    id == opairshare_target_id && t->used && t->created &&
		    t->mapped && t->ready && !t->deleting &&
		    !t->he_active && !t->he_upgrade_tried &&
		    opairshare_awdl_peer_he_cap(t->mac) == 1) {
			t->he_upgrade_tried = true;
			do_upgrade = true;
		}
		spin_unlock_irqrestore(&opairshare_target_lock, flags);
		if (do_upgrade && !cds_is_driver_recovering())
			opairshare_target_send_assoc_ex(wma, id, t, true);
	}
	mutex_unlock(&opairshare_target_ensure_mutex);
}
static DECLARE_WORK(opairshare_he_upgrade_work, opairshare_he_upgrade_work_fn);

static void opairshare_target_maybe_schedule_he_upgrade(const u8 *mac)
{
	unsigned long flags;
	struct opairshare_target_peer *t;
	bool sched = false;

	if (!READ_ONCE(passthru_awdl_target_assoc) ||
	    READ_ONCE(passthru_awdl_tx_he) == 0 || !mac)
		return;
	spin_lock_irqsave(&opairshare_target_lock, flags);
	if (opairshare_target_armed && !opairshare_target_fault) {
		t = opairshare_target_find(mac);
		if (t && t->created && t->mapped && t->ready && !t->deleting &&
		    !t->he_active && !t->he_upgrade_tried)
			sched = true;
	}
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	if (sched)
		schedule_work(&opairshare_he_upgrade_work);
}

static int opairshare_target_stop(tp_wma_handle wma, u8 id)
{
    unsigned int i;
    unsigned long flags;
    int rc;
    spin_lock_irqsave(&opairshare_target_lock, flags);
    opairshare_target_armed = false;
    opairshare_ba_reneg_pending = false;
    atomic_set(&opairshare_tdls_prune_req, 0);
    atomic_set(&opairshare_ba_rebuild_req, 0);
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
    cancel_work_sync(&opairshare_ba_reneg_work);
    cancel_work_sync(&opairshare_he_upgrade_work);
    if (READ_ONCE(opairshare_target_fault)) return -EIO;
    for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
        rc = opairshare_target_stop_peer(wma, id, &opairshare_targets[i]);
        if (rc) return rc;
    }
    spin_lock_irqsave(&opairshare_target_lock, flags);
    opairshare_target_id = WLAN_INVALID_VDEV_ID;
    opairshare_target_vdev_configured = false;
    memset(opairshare_targets, 0, sizeof(opairshare_targets));
    spin_unlock_irqrestore(&opairshare_target_lock, flags);
    return 0;
}

static void opairshare_target_abandon(tp_wma_handle wma, u8 id)
{
	u8 macs[OPAIRSHARE_TARGET_SLOTS][ETH_ALEN];
	unsigned int count = 0, i;
	unsigned long flags;

	spin_lock_irqsave(&opairshare_target_lock, flags);
	for (i = 0; i < OPAIRSHARE_TARGET_SLOTS; i++) {
		if (opairshare_targets[i].used && opairshare_targets[i].created) {
			ether_addr_copy(macs[count], opairshare_targets[i].mac);
			count++;
		}
	}
	opairshare_target_armed = false;
	opairshare_target_fault = false;
	opairshare_target_vdev_configured = false;
	opairshare_target_id = WLAN_INVALID_VDEV_ID;
	opairshare_ba_reneg_pending = false;
	atomic_set(&opairshare_tdls_prune_req, 0);
	atomic_set(&opairshare_ba_rebuild_req, 0);
	memset(opairshare_targets, 0, sizeof(opairshare_targets));
	spin_unlock_irqrestore(&opairshare_target_lock, flags);
	cancel_work_sync(&opairshare_ba_reneg_work);
	cancel_work_sync(&opairshare_he_upgrade_work);

	if (!wma || id >= wma->max_bssid)
		return;
	for (i = 0; i < count; i++) {
		QDF_STATUS st = wma_remove_peer(wma, macs[i], id, true);
		pr_info("OPAIRSHARETARGET: abandon vdev=%u mac=%pM status=%u\n",
			id, macs[i], st);
	}
}
