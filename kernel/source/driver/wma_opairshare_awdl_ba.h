/* SPDX-License-Identifier: GPL-2.0-only */
/* Included at the end of wma_opairshare_pas_mgmt.h. BA work shares the bridge's
 * ordered queue and pending count, so the existing stop drains it too. */
static bool passthru_awdl_addba;
module_param(passthru_awdl_addba, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_addba, "Answer AWDL ADDBA using native CDP RX BA setup");
static unsigned int passthru_awdl_ba_window = 64;
module_param(passthru_awdl_ba_window, uint, 0644);
/* Ceiling for the negotiated window.
 *
 * This used to be a literal 64, so writing 256 to passthru_awdl_ba_window was
 * accepted by the setter, echoed back by /sys, and then silently cut to 64
 * before the value ever reached the firmware -- the parameter read 256 while
 * the session ran at 64.  The limit was never a hardware one:
 * hal_get_rx_max_ba_window_qca5332() reports HAL_RX_BA_WINDOW_1024, and
 * dp_rx_tid.c takes QDF_MIN(requested, that) before sizing the REO queue.
 * 256 is also the largest window the ADDBA field expresses cleanly together
 * with the host reorder ring, which is sized by OPAIRSHARE_ORDER_WINDOW in
 * wlan_hdd_opairshare_rx_order.h -- keep the two in step.
 */
#define OPAIRSHARE_BA_WINDOW_MAX 256
/* A-MSDU Supported in the BA Parameter Set we answer with (bit 0 of dword 4
 * of the ADDBA Response; see struct ieee80211_ba_parameterset in
 * cdp_txrx_mob_def.h, B0).
 *
 * This was hardcoded to 0 -- the response said "this end cannot receive
 * A-MSDU" while the TX side was busy merging up to 5 MSDUs into one MPDU.  A
 * peer honours that bit: the iPhone answered by sending one MSDU per MPDU,
 * which is the 3.42 MB/s tier the reference driver measures before it switches
 * to two-subframe A-MSDUs (13.00 MB/s stage average, 29.54 MB/s single-burst
 * peak once it does).
 *
 * Setting the bit is not a lie, because the receive side never had to
 * deaggregate: the REO splits an A-MSDU into an nbuf chain with one MSDU per
 * buffer before the host sees it (dp_rx.c::dp_rx_msdu_stats_update() decides
 * "non A-MSDU" as qdf_nbuf_is_rx_chfrag_start() & ..._end() both true, so a
 * chain *is* an A-MSDU, already split).  What the HOST does have to agree to
 * is the size: 802.11-2016 caps an A-MSDU at 11454 octets and our REO queues
 * are sized from passthru_awdl_ba_window / amsdu_bytes, both of which are
 * already at their maxima here.
 *
 * Writable at runtime so the claim can be tested against the peer in one
 * session: 1 = advertise, 0 = the old behaviour, byte for byte.
 */
static unsigned int passthru_awdl_ba_amsdu = 1;
module_param(passthru_awdl_ba_amsdu, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_ba_amsdu,
	"Advertise A-MSDU Supported in the ADDBA Response (0=never, default 1)");
static atomic64_t opairshare_ba_requests = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_prepared = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_tx_ok = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_tx_failed = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_setup_failed = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_superseded = ATOMIC64_INIT(0);
static atomic64_t opairshare_ba_delba = ATOMIC64_INIT(0);
/* The window the DP actually ended up with, not the one we asked for.
 * cdp_addba_responsesetup() hands back the value it programmed, so this is the
 * only number that can tell a real 256 from a clamped one.  Absent it, the
 * parameter read 256 and the session ran at whatever the clamp allowed, with
 * nothing in /sys to show the difference.
 */
static atomic64_t opairshare_ba_window_eff = ATOMIC64_INIT(0);
static int opairshare_ba_stats_get(char *out, const struct kernel_param *kp)
{
	(void)kp;
	return scnprintf(out, 256,
		"enabled=%u window=%u window_eff=%lld amsdu=%u requests=%lld prepared=%lld tx_ok=%lld tx_failed=%lld setup_failed=%lld superseded=%lld delba=%lld\n",
		READ_ONCE(passthru_awdl_addba), READ_ONCE(passthru_awdl_ba_window),
		(long long)atomic64_read(&opairshare_ba_window_eff),
		READ_ONCE(passthru_awdl_ba_amsdu),
		(long long)atomic64_read(&opairshare_ba_requests),
		(long long)atomic64_read(&opairshare_ba_prepared),
		(long long)atomic64_read(&opairshare_ba_tx_ok),
		(long long)atomic64_read(&opairshare_ba_tx_failed),
		(long long)atomic64_read(&opairshare_ba_setup_failed),
		(long long)atomic64_read(&opairshare_ba_superseded),
		(long long)atomic64_read(&opairshare_ba_delba));
}
static const struct kernel_param_ops opairshare_ba_stats_ops = { .get = opairshare_ba_stats_get };
module_param_cb(opairshare_ba_stats, &opairshare_ba_stats_ops, NULL, 0444);

struct opairshare_ba_event {
	struct work_struct work;
	struct work_struct native_work;
	struct wlan_objmgr_vdev *vdev;
	u8 frame[33];
	u16 freq;
	u8 tid;
	u32 ba_gen;
	bool prepared;
};
void opairshare_pas_rx_order_start(const u8 *peer, u16 ssn);
void opairshare_pas_rx_order_end(const u8 *peer);

#define OPAIRSHARE_BA_DEDUP_SLOTS 16
struct opairshare_ba_dedup_entry {
	u8 peer[ETH_ALEN];
	u8 tid;
	u8 token;
	unsigned long jiffies;
	bool valid;
};
static struct opairshare_ba_dedup_entry opairshare_ba_dedup[OPAIRSHARE_BA_DEDUP_SLOTS];
static unsigned int opairshare_ba_dedup_next;

static void opairshare_ba_dedup_clear_peer_tid(const u8 *peer, u8 tid)
{
	unsigned int i;

	for (i = 0; i < OPAIRSHARE_BA_DEDUP_SLOTS; i++) {
		if (opairshare_ba_dedup[i].valid &&
		    opairshare_ba_dedup[i].tid == tid &&
		    ether_addr_equal(opairshare_ba_dedup[i].peer, peer))
			opairshare_ba_dedup[i].valid = false;
	}
}

static bool opairshare_ba_dedup_seen(const u8 *peer, u8 tid, u8 token)
{
	unsigned int i;

	for (i = 0; i < OPAIRSHARE_BA_DEDUP_SLOTS; i++) {
		if (opairshare_ba_dedup[i].valid &&
		    opairshare_ba_dedup[i].tid == tid &&
		    opairshare_ba_dedup[i].token == token &&
		    ether_addr_equal(opairshare_ba_dedup[i].peer, peer) &&
		    time_before(jiffies, opairshare_ba_dedup[i].jiffies +
					 msecs_to_jiffies(500)))
			return true;
	}
	return false;
}

static void opairshare_ba_dedup_record(const u8 *peer, u8 tid, u8 token)
{
	unsigned int idx = opairshare_ba_dedup_next++ & (OPAIRSHARE_BA_DEDUP_SLOTS - 1);

	memcpy(opairshare_ba_dedup[idx].peer, peer, ETH_ALEN);
	opairshare_ba_dedup[idx].tid = tid;
	opairshare_ba_dedup[idx].token = token;
	opairshare_ba_dedup[idx].jiffies = jiffies;
	opairshare_ba_dedup[idx].valid = true;
}

/* Tracks the active in-flight DP RX BA negotiation generation per (peer, tid).
 * Serializes DP BA state transitions between opairshare_ba_worker (ordered wq)
 * and opairshare_ba_complete (WMI mgmt TX completion callback): if a peer
 * retries ADDBA Request with a fresh dialog token while our earlier ADDBA
 * Response is still stalled in firmware (~1 s), we abort the stale
 * DP_RX_BA_IN_PROGRESS state, immediately process the newer request, and bump
 * the generation so the delayed completion of the superseded frame becomes a
 * harmless no-op instead of corrupting active_ba_session_cnt or tearing down
 * the newer BA session.
 */
#define OPAIRSHARE_BA_GEN_SLOTS 32
struct opairshare_ba_gen_entry {
	u8 peer[ETH_ALEN];
	u8 tid;
	u32 gen;
	bool in_progress;
	bool valid;
};
static DEFINE_SPINLOCK(opairshare_ba_dp_lock);
static struct opairshare_ba_gen_entry opairshare_ba_gens[OPAIRSHARE_BA_GEN_SLOTS];
static u32 opairshare_ba_gen_seq;
static unsigned int opairshare_ba_gen_next;

static u32 opairshare_ba_next_gen_locked(void)
{
	if (!++opairshare_ba_gen_seq)
		++opairshare_ba_gen_seq;
	return opairshare_ba_gen_seq;
}

static struct opairshare_ba_gen_entry *
opairshare_ba_gen_find_locked(const u8 *peer, u8 tid)
{
	unsigned int i;

	for (i = 0; i < OPAIRSHARE_BA_GEN_SLOTS; i++) {
		if (opairshare_ba_gens[i].valid &&
		    opairshare_ba_gens[i].tid == tid &&
		    ether_addr_equal(opairshare_ba_gens[i].peer, peer))
			return &opairshare_ba_gens[i];
	}
	return NULL;
}

static struct opairshare_ba_gen_entry *
opairshare_ba_gen_acquire_locked(const u8 *peer, u8 tid)
{
	struct opairshare_ba_gen_entry *entry;
	unsigned int i, idx;

	entry = opairshare_ba_gen_find_locked(peer, tid);
	if (!entry) {
		for (i = 0; i < OPAIRSHARE_BA_GEN_SLOTS; i++) {
			if (!opairshare_ba_gens[i].valid) {
				entry = &opairshare_ba_gens[i];
				break;
			}
		}
	}
	if (!entry) {
		for (i = 0; i < OPAIRSHARE_BA_GEN_SLOTS; i++) {
			idx = (opairshare_ba_gen_next + i) &
			      (OPAIRSHARE_BA_GEN_SLOTS - 1);
			if (!opairshare_ba_gens[idx].in_progress) {
				opairshare_ba_gen_next = idx + 1;
				entry = &opairshare_ba_gens[idx];
				break;
			}
		}
	}
	if (!entry) {
		idx = opairshare_ba_gen_next++ & (OPAIRSHARE_BA_GEN_SLOTS - 1);
		entry = &opairshare_ba_gens[idx];
	}
	memcpy(entry->peer, peer, ETH_ALEN);
	entry->tid = tid;
	entry->gen = opairshare_ba_next_gen_locked();
	entry->in_progress = true;
	entry->valid = true;
	return entry;
}

static void opairshare_ba_release(struct opairshare_ba_event *e)
{
	wlan_objmgr_vdev_release_ref(e->vdev, WLAN_MGMT_NB_ID);
	kfree(e);
	opairshare_bridge_done();
}

#include "wma_opairshare_native_rx_work.h"

static void opairshare_ba_finish(struct opairshare_ba_event *e, int status)
{
	void *soc = cds_get_context(QDF_MODULE_ID_SOC);
	struct opairshare_ba_gen_entry *entry;
	bool stale = false;
	u32 cur_gen = 0;
	int rc = 0;

	if (e->prepared) {
		spin_lock_bh(&opairshare_ba_dp_lock);
		entry = opairshare_ba_gen_find_locked(e->frame + 10, e->tid);
		if (entry && entry->in_progress && entry->gen == e->ba_gen) {
			entry->in_progress = false;
			rc = soc ? cdp_addba_resp_tx_completion(soc,
				e->frame + 10, wlan_vdev_get_id(e->vdev),
				e->tid, status) : -ENODEV;
		} else {
			stale = true;
			cur_gen = entry ? entry->gen : 0;
		}
		spin_unlock_bh(&opairshare_ba_dp_lock);
	}
	if (stale) {
		pr_info("OPAIRSHAREBA: complete-stale peer=%pM tid=%u gen=%u cur=%u status=%d\n",
			e->frame + 10, e->tid, e->ba_gen, cur_gen, status);
		opairshare_ba_release(e);
		return;
	}
	if (!status && !rc)
		atomic64_inc(&opairshare_ba_tx_ok);
	else
		atomic64_inc(&opairshare_ba_tx_failed);
	if (e->prepared && !status && !rc && e->tid == 0)
		opairshare_pas_rx_order_start(e->frame + 10,
			(e->frame[31] | (e->frame[32] << 8)) >> 4);
	pr_info("OPAIRSHAREBA: complete peer=%pM tid=%u gen=%u status=%d dp=%d\n",
		e->frame + 10, e->tid, e->ba_gen, status, rc);
	if (e->prepared && !status && !rc && opairshare_native_rx_queue(e))
		return;
	opairshare_ba_release(e);
}

static QDF_STATUS opairshare_ba_complete(void *context, qdf_nbuf_t buf,
				  uint32_t status, void *params)
{
	struct opairshare_ba_event *e = context;
	(void)params;
	cds_packet_free(buf);
	opairshare_ba_finish(e, status);
	return QDF_STATUS_SUCCESS;
}

static void opairshare_ba_worker(struct work_struct *work)
{
	struct opairshare_ba_event *e = container_of(work, struct opairshare_ba_event, work);
	tp_wma_handle wma = cds_get_context(QDF_MODULE_ID_WMA);
	void *soc = cds_get_context(QDF_MODULE_ID_SOC);
	struct wlan_objmgr_peer *self;
	struct opairshare_ba_gen_entry *entry;
	struct wmi_mgmt_params mgmt = {0};
	u8 *f = e->frame, *data, token;
	u8 id = wlan_vdev_get_id(e->vdev);
	u16 param, window, ssn, timeout, code;
	bool superseded = false;
	qdf_nbuf_t buf;
	int rc;

	if (!READ_ONCE(opairshare_bridge_accepting) || !wma || !soc ||
	    !READ_ONCE(passthru_awdl_addba))
		goto out;
	if (f[25] == 2) {
		param = f[26] | (f[27] << 8);
		e->tid = param >> 12;
		opairshare_ba_dedup_clear_peer_tid(f + 10, e->tid);
		if (opairshare_awdl_target_match(id, f + 10)) {
			if (param & BIT(11)) {
				/* Initiator=1: sender tearing down our RX BA agreement. */
				if (e->tid == 0)
					opairshare_pas_rx_order_end(f + 10);
				spin_lock_bh(&opairshare_ba_dp_lock);
				entry = opairshare_ba_gen_find_locked(f + 10, e->tid);
				if (entry && entry->in_progress) {
					entry->in_progress = false;
					entry->gen = opairshare_ba_next_gen_locked();
					rc = cdp_addba_resp_tx_completion(soc,
						f + 10, id, e->tid,
						WMI_MGMT_TX_COMP_TYPE_DISCARD);
				} else {
					rc = cdp_delba_process(soc, f + 10, id,
						e->tid, f[28] | (f[29] << 8));
				}
				spin_unlock_bh(&opairshare_ba_dp_lock);
				atomic64_inc(&opairshare_ba_delba);
				pr_info("OPAIRSHAREBA: delba-rx peer=%pM tid=%u rc=%d\n",
					f + 10, e->tid, rc);
			} else {
				/* Initiator=0: recipient tearing down our TX BA agreement;
				 * schedule TX BA renegotiation so HW A-MPDU recovers.
				 */
				atomic64_inc(&opairshare_ba_delba);
				pr_info("OPAIRSHAREBA: delba-tx peer=%pM tid=%u -> reneg\n",
					f + 10, e->tid);
				opairshare_awdl_ba_reneg_kick_mac(id, f + 10, e->tid);
			}
		}
		goto out;
	}
	param = f[27] | (f[28] << 8);
	e->tid = (param >> 2) & 15;
	/* WMI RX and native monitor RX can both deliver the same ADDBA Request;
	 * skip duplicate (peer, tid, token) within 500 ms across a 16-entry ring
	 * so concurrent TID 0/5/6 negotiations cannot race with in-flight replies.
	 */
	if (opairshare_ba_dedup_seen(f + 10, e->tid, f[26]))
		goto out;
	opairshare_target_reserve(wma, e->vdev, id, f + 10);
	rc = -ENOENT;
	if (!opairshare_awdl_target_match(id, f + 10))
		goto failed;
	opairshare_awdl_target_touch(id, f + 10);
	rc = opairshare_target_ensure(wma, e->vdev, id, f + 10);
	if (rc)
		goto failed;
	window = min_t(unsigned int, READ_ONCE(passthru_awdl_ba_window),
		       OPAIRSHARE_BA_WINDOW_MAX);
	window = max_t(unsigned int, window, 1);
	if (param >> 6)
		window = min_t(u16, window, param >> 6);
	ssn = (f[31] | (f[32] << 8)) >> 4;
	timeout = f[29] | (f[30] << 8);
	/* Tear down any active BA session on this TID before re-setup so REO
	 * always transitions cleanly from INACTIVE -> IN_PROGRESS -> ACTIVE.
	 * If a previous ADDBA Response mgmt TX for this (peer, tid) is still
	 * stalled in firmware (leaving DP stuck in DP_RX_BA_IN_PROGRESS while
	 * the peer retries with a newer dialog token), abort the stale
	 * IN_PROGRESS state and retry immediately under opairshare_ba_dp_lock.
	 */
	spin_lock_bh(&opairshare_ba_dp_lock);
	entry = opairshare_ba_gen_find_locked(f + 10, e->tid);
	cdp_delba_process(soc, f + 10, id, e->tid, 0);
	rc = cdp_addba_requestprocess(soc, f + 10, id, f[26], e->tid,
		timeout, window, ssn);
	if (rc && entry && entry->in_progress) {
		entry->in_progress = false;
		entry->gen = opairshare_ba_next_gen_locked();
		cdp_addba_resp_tx_completion(soc, f + 10, id, e->tid,
			WMI_MGMT_TX_COMP_TYPE_DISCARD);
		rc = cdp_addba_requestprocess(soc, f + 10, id, f[26], e->tid,
			timeout, window, ssn);
		if (!rc)
			superseded = true;
	}
	if (!rc) {
		entry = opairshare_ba_gen_acquire_locked(f + 10, e->tid);
		e->ba_gen = entry->gen;
		e->prepared = true;
		rc = cdp_addba_responsesetup(soc, f + 10, id, e->tid, &token,
			&code, &window, &timeout);
	}
	spin_unlock_bh(&opairshare_ba_dp_lock);
	if (!e->prepared)
		goto failed;
	if (superseded)
		atomic64_inc(&opairshare_ba_superseded);
	opairshare_ba_dedup_record(f + 10, e->tid, f[26]);
	if (rc || code)
		goto abort;
	if (e->tid == 0 || !atomic64_read(&opairshare_ba_window_eff))
		atomic64_set(&opairshare_ba_window_eff, window);
	atomic64_inc(&opairshare_ba_prepared);
	rc = cds_packet_alloc(64, (void **)&data, (void **)&buf);
	if (rc)
		goto abort;
	memset(data, 0, 33);
	data[0] = 0xd0;
	memcpy(data + 4, f + 10, 6);
	memcpy(data + 10, f + 4, 6);
	memcpy(data + 16, f + 16, 6);
	data[24] = 3;
	data[25] = 1;
	data[26] = token;
	/* Immediate BA, plus A-MSDU Supported when advertised.  Bit 0 told the
	 * peer "no A-MSDU here" for the whole life of this file; see the note on
	 * passthru_awdl_ba_amsdu above for what that cost and why it is safe.
	 */
	param = (window << 6) | (e->tid << 2) | BIT(1);
	if (READ_ONCE(passthru_awdl_ba_amsdu))
		param |= BIT(0);
	data[29] = param;
	data[30] = param >> 8;
	data[31] = timeout;
	data[32] = timeout >> 8;
	self = wlan_objmgr_get_peer(wma->psoc,
		wlan_objmgr_pdev_get_pdev_id(wma->pdev),
		wlan_vdev_mlme_get_macaddr(e->vdev), WLAN_MGMT_NB_ID);
	if (!self) {
		cds_packet_free(buf);
		goto abort;
	}
	mgmt.tx_frame = buf;
	mgmt.frm_len = 33;
	mgmt.vdev_id = id;
	mgmt.pdata = data;
	mgmt.chanfreq = READ_ONCE(passthru_mgmt_home_channel) ? 0 : e->freq;
	mgmt.tx_params_valid = true;
	wma_update_tx_send_params(&mgmt.tx_param, RATEID_6MBPS);
	mgmt.qdf_ctx = cds_get_context(QDF_MODULE_ID_QDF_DEVICE);
	mgmt.use_6mbps = true;
	mgmt.tx_type = GENERIC_NODOWLOAD_ACK_COMP_INDEX;
	pr_info("OPAIRSHAREBA: response peer=%pM token=%u tid=%u window=%u req=%u ssn=%u gen=%u%s\n",
		f + 10, token, e->tid, window, (unsigned int)(param >> 6), ssn,
		e->ba_gen, superseded ? " (superseded)" : "");
	/* The management framework stores e as the completion context. On
	 * submission failure it returns the buffer to us without a callback. */
	rc = wlan_mgmt_txrx_mgmt_frame_tx(self, e, buf, NULL, opairshare_ba_complete,
		WLAN_UMAC_COMP_MLME, &mgmt);
	wlan_objmgr_peer_release_ref(self, WLAN_MGMT_NB_ID);
	if (!rc)
		return;
	cds_packet_free(buf);
abort:
	opairshare_ba_finish(e, WMI_MGMT_TX_COMP_TYPE_DISCARD);
	return;
failed:
	atomic64_inc(&opairshare_ba_setup_failed);
	pr_info("OPAIRSHAREBA: setup_failed peer=%pM tid=%u rc=%d\n", f + 10, e->tid, rc);
out:
	opairshare_ba_release(e);
}

/* IRQ-safe, borrowed skb. Native monitor and WMI RX may both observe an
 * action; return true when this frame is a PASSTHRU AWDL ADDBA/DELBA that we
 * claimed and queued so WMI MGMT RX does not also hand it to native PE/LIM
 * (which otherwise races with opairshare_ba_worker on dp_rx_tid.ba_status). */
bool opairshare_pas_ba_rx(struct sk_buff *skb, u16 rtlen)
{
	struct opairshare_ba_event *e;
	tp_wma_handle wma;
	struct wlan_objmgr_vdev *vdev;
	u8 f[33] = {0}, id;
	u16 fc, param;
	unsigned long flags;
	unsigned int len = skb->len - rtlen;
	if (!READ_ONCE(passthru_awdl_addba) || len < 30 ||
	    skb_copy_bits(skb, rtlen, f, min_t(unsigned int, len, sizeof(f))))
		return false;
	fc = f[0] | (f[1] << 8);
	if ((fc & ~IEEE80211_FCTL_RETRY) != IEEE80211_STYPE_ACTION || f[24] != 3 ||
	    (f[25] != 0 && f[25] != 2) || (f[4] & 1) || !is_valid_ether_addr(f + 10))
		return false;
	if (f[25] == 0) {
		param = f[27] | (f[28] << 8);
		if (len < 33 || !(param & BIT(1)) || ((param >> 2) & 15) > 7)
			return false;
	}
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma)
		return false;
	e = kzalloc(sizeof(*e), GFP_ATOMIC);
	if (!e)
		return false;
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	id = opairshare_bridge_id;
	/* Never drop ADDBA/DELBA control frames due to TX data backpressure. */
	if (!opairshare_bridge_accepting || !opairshare_bridge_wq || id >= wma->max_bssid)
		goto unlock;
	vdev = wma->interfaces[id].vdev;
	if (!vdev || !ether_addr_equal(f + 4, wlan_vdev_mlme_get_macaddr(vdev)) ||
	    QDF_IS_STATUS_ERROR(wlan_objmgr_vdev_try_get_ref(vdev, WLAN_MGMT_NB_ID)))
		goto unlock;
	if (!try_module_get(THIS_MODULE)) {
		wlan_objmgr_vdev_release_ref(vdev, WLAN_MGMT_NB_ID);
		goto unlock;
	}
	e->vdev = vdev;
	e->freq = opairshare_bridge_freq;
	memcpy(e->frame, f, sizeof(f));
	INIT_WORK(&e->work, opairshare_ba_worker);
	atomic64_inc(&opairshare_bridge_pending);
	if (!f[25])
		atomic64_inc(&opairshare_ba_requests);
	queue_work(opairshare_ba_wq ? opairshare_ba_wq : opairshare_bridge_wq, &e->work);
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	return true;
unlock:
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	kfree(e);
	return false;
}
