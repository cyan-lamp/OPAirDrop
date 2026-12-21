/* SPDX-License-Identifier: GPL-2.0-only */
/* Included by wlan_hdd_wondertap.c; native monitor companion RX prototype. */
#if defined(DRIVER_PASSTHRU_MODE) && defined(FEATURE_MONITOR_MODE_SUPPORT)
#include <linux/if_ether.h>
#include <linux/skbuff.h>
#include <linux/atomic.h>
#include "wlan_hdd_tx_rx.h"
#include "wlan_pkt_capture_ucfg_api.h"

static bool passthru_aux_monitor;
module_param(passthru_aux_monitor, bool, 0644);
MODULE_PARM_DESC(passthru_aux_monitor, "Opt-in native monitor RX companion for PAS/NDI");

/* Runtime-writable on purpose (2026-11-22): the shipped bytes kept in the
 * "gz.bak" payload under kernel deliver AWDL data through the DP raw
 * path, not through this monitor -- measured over one boot, the monitor moved
 * 3.2 MB in 8 099 packets while `wonder0` moved 88.3 MB in 71 825, a 27x
 * difference on the same traffic.  The overlay build depends on the monitor
 * instead, and that is where its 1/12..1/20 receive throughput comes from.
 * Making this writable is what lets the two paths be compared on one binary:
 * write 0 to take the monitor out without an insmod, write 1 to put it back.
 * The default is still off, nothing turns it on by itself. */

/* Match the auxiliary monitor channel to the primary PAS vdev.
 *
 * The primary vdev starts at 80 MHz EHT (chanmode 26, 2SS) whenever the
 * passthru channel request is wide, but the monitor used to be pinned to
 * 20 MHz / 11n unconditionally.  An iPhone sending at 80 MHz then arrives at
 * a receiver listening on a 20 MHz slice: measured 2026-11-22, 41% of frames
 * (1582 of 3860) were flagged incomplete at passthru_raw_admit while the
 * receive direction idled at ~0.1-0.5 MB/s against a 3-4 MB/s TX direction.
 * Bringing the monitor up on the same width/PHY as the data vdev lets it copy
 * the whole PPDU instead of a fragment.
 *
 * Runtime-writable on purpose: a wide monitor on this firmware has historically
 * (2026-11-22) triggered `cause=7003` recovery on some builds.  Write 0 to fall
 * back to the old 20 MHz / 11n behaviour with no rebuild.  Gated on the same
 * opairshare_passthru_want_wide() the data vdev uses, so a narrow bring-up is
 * left byte-for-byte unchanged.
 */
static bool passthru_aux_wide = true;
module_param(passthru_aux_wide, bool, 0644);
MODULE_PARM_DESC(passthru_aux_wide,
    "Bring the aux monitor up at 80 MHz EHT to match the primary vdev (0=legacy 20 MHz 11n)");

extern bool opairshare_passthru_want_wide(void);

/* Direct auxiliary creation must mirror the native OTHER_BSS setup. */
static bool opairshare_aux_flags_owned;
static uint32_t opairshare_aux_saved_flags;

bool opairshare_aux_monitor_coexist_owned(void)
{
	return READ_ONCE(opairshare_aux_flags_owned);
}



static bool passthru_sta_regular_rx;
module_param(passthru_sta_regular_rx, bool, 0644);
MODULE_PARM_DESC(passthru_sta_regular_rx,
	"Opt-in native STA HOST_BUF selection with auxiliary monitor status/delivery");

bool opairshare_aux_monitor_regular_rx(void)
{
	return passthru_sta_regular_rx && READ_ONCE(opairshare_aux_flags_owned);
}


static bool passthru_sta_action_rx;
module_param(passthru_sta_action_rx, bool, 0644);
MODULE_PARM_DESC(passthru_sta_action_rx,
	"Opt-in Action/Action-no-ACK FP reception with native STA HOST_BUF");

bool opairshare_aux_monitor_action_rx(void)
{
	return passthru_sta_action_rx && opairshare_aux_monitor_regular_rx();
}

static bool passthru_pas_discovery_actions;
module_param(passthru_pas_discovery_actions, bool, 0644);
MODULE_PARM_DESC(passthru_pas_discovery_actions, "Opt-in MO Action discovery alongside native FP RAW data");
bool opairshare_pas_discovery_actions(void)
{
	return passthru_pas_discovery_actions && opairshare_aux_monitor_action_rx();
}

static bool passthru_sta_rx_probe;
module_param(passthru_sta_rx_probe, bool, 0644);
MODULE_PARM_DESC(passthru_sta_rx_probe,
	"Diagnostic only: phase pauses and regular RX selection with live monitor");
extern int opairshare_coexist_rx_probe(void *handle, unsigned int action);
extern int opairshare_coexist_sync_lmac(void *handle, uint8_t target_lmac,
					bool force_rearm);
extern int opairshare_coexist_reset_rxdma(void *handle);
extern uint8_t policy_mgr_opairshare_pas_mac(struct wlan_objmgr_psoc *psoc);

static int opairshare_aux_rx_probe(const char *phase, unsigned int action)
{
	int ret;

	if (!passthru_sta_rx_probe)
		return 0;
	if (!opairshare_aux_flags_owned)
		return -EPERM;
	pr_info("OPAIRSHARECOEXPHASE: phase=%s begin\n", phase);
	ret = opairshare_coexist_rx_probe(cds_get_context(QDF_MODULE_ID_SOC), action);
	if (ret)
		return ret;
	/* RTNL and the enclosing Wondertap creation transaction serialize teardown.
	 * This opt-in pause enables bound-wlan0 traffic measurement by phase.
	 */
	msleep(3000);
	pr_info("OPAIRSHARECOEXPHASE: phase=%s end\n", phase);
	return 0;
}

static int opairshare_aux_set_flags(struct hdd_context *hdd_ctx)
{
	void *soc = cds_get_context(QDF_MODULE_ID_SOC);
	cdp_config_param_type value = {0};
	QDF_STATUS status;

	if (!policy_mgr_opairshare_sta_coexist_enabled())
		return 0;
	if (!soc || opairshare_aux_flags_owned)
		return -EBUSY;
	status = cdp_txrx_get_psoc_param(soc, CDP_MONITOR_FLAG, &value);
	if (QDF_IS_STATUS_ERROR(status))
		return qdf_status_to_os_return(status);
	opairshare_aux_saved_flags = value.cdp_monitor_flag;
	opairshare_aux_flags_owned = true;
	ucfg_dp_set_mon_conf_flags(hdd_ctx->psoc,
		opairshare_aux_saved_flags | QDF_MONITOR_FLAG_OTHER_BSS);
	status = cdp_txrx_get_psoc_param(soc, CDP_MONITOR_FLAG, &value);
	if (QDF_IS_STATUS_ERROR(status) ||
	    value.cdp_monitor_flag != (opairshare_aux_saved_flags | QDF_MONITOR_FLAG_OTHER_BSS))
		return -EIO;
	pr_info("OPAIRSHARECOEXMON: saved_flags=%u actual_flags=%u\n",
		opairshare_aux_saved_flags, value.cdp_monitor_flag);
	return 0;
}

static int opairshare_aux_restore_flags(struct hdd_context *hdd_ctx)
{
	void *soc = cds_get_context(QDF_MODULE_ID_SOC);
	cdp_config_param_type value = {0};
	QDF_STATUS status;

	if (!opairshare_aux_flags_owned)
		return 0;
	if (!soc)
		return -EIO;
	status = cdp_txrx_get_psoc_param(soc, CDP_MONITOR_FLAG, &value);
	if (QDF_IS_STATUS_ERROR(status) ||
	    (value.cdp_monitor_flag != opairshare_aux_saved_flags &&
	     value.cdp_monitor_flag != (opairshare_aux_saved_flags | QDF_MONITOR_FLAG_OTHER_BSS)))
		return -EIO;
	ucfg_dp_set_mon_conf_flags(hdd_ctx->psoc, opairshare_aux_saved_flags);
	status = cdp_txrx_get_psoc_param(soc, CDP_MONITOR_FLAG, &value);
	if (QDF_IS_STATUS_ERROR(status) || value.cdp_monitor_flag != opairshare_aux_saved_flags)
		return -EIO;
	opairshare_aux_flags_owned = false;
	pr_info("OPAIRSHARECOEXMON: restored_flags=%u\n", value.cdp_monitor_flag);
	return 0;
}

static struct hdd_adapter *opairshare_aux_adapter;

bool opairshare_aux_adapter_present(void)
{
	return READ_ONCE(opairshare_aux_adapter) != NULL;
}

static DEFINE_MUTEX(opairshare_aux_route_lock);
static struct net_device *opairshare_aux_target;
static bool opairshare_aux_tap_registered;
static bool opairshare_aux_forward_enabled;
static uint32_t opairshare_aux_freq = 5745;
static atomic64_t opairshare_aux_seen = ATOMIC64_INIT(0);
static atomic64_t opairshare_aux_forwarded = ATOMIC64_INIT(0);
static atomic64_t opairshare_aux_dropped = ATOMIC64_INIT(0);
static struct packet_type opairshare_aux_tap;

#include "wlan_hdd_opairshare_rx_ring_switch.h"

static void opairshare_aux_dbs_resync_fn(struct work_struct *work);
static DECLARE_DELAYED_WORK(opairshare_aux_dbs_work, opairshare_aux_dbs_resync_fn);
static atomic_t opairshare_aux_last_sta_freq = ATOMIC_INIT(0);
static atomic_t opairshare_aux_last_pas_mac = ATOMIC_INIT(-1);
static unsigned int passthru_aux_dbs_defer_ms = 500;
module_param(passthru_aux_dbs_defer_ms, uint, 0644);
MODULE_PARM_DESC(passthru_aux_dbs_defer_ms,
	"Defer same-MAC mon_vdev retune during active transfer (ms, 0=disable defer)");
extern bool opairshare_coex_transfer_active(void);
extern bool opairshare_passthru_bulk_active(void);

void opairshare_aux_schedule_dbs_resync(uint32_t sta_freq)
{
	int prev_freq;

	if (!READ_ONCE(opairshare_aux_flags_owned) ||
	    !READ_ONCE(opairshare_aux_forward_enabled))
		return;
	prev_freq = atomic_xchg(&opairshare_aux_last_sta_freq, (int)sta_freq);
	/* Skip redundant same-channel notifications (including repeated MCC
	 * updates on the same STA channel) so active transfers are not
	 * disrupted by unnecessary monitor vdev stop/start retunes.
	 */
	if (prev_freq == (int)sta_freq)
		return;
	mod_delayed_work(system_wq, &opairshare_aux_dbs_work,
			 msecs_to_jiffies(300));
}

static void opairshare_aux_dbs_resync_fn(struct work_struct *work)
{
	struct hdd_adapter *mon;
	struct hdd_monitor_ctx *ctx;
	struct osif_vdev_sync *sync;
	void *soc;
	uint32_t target_freq;
	uint8_t cur_pas_mac = 0xff;
	int last_pas_mac;
	unsigned int defer_ms;
	int ret;

	(void)work;
	if (!READ_ONCE(opairshare_aux_flags_owned) ||
	    !READ_ONCE(opairshare_aux_forward_enabled))
		return;
	mon = READ_ONCE(opairshare_aux_adapter);
	if (mon && mon->hdd_ctx)
		cur_pas_mac = policy_mgr_opairshare_pas_mac(mon->hdd_ctx->psoc);
	last_pas_mac = atomic_read(&opairshare_aux_last_pas_mac);
	defer_ms = READ_ONCE(passthru_aux_dbs_defer_ms);
	/* Only defer same-MAC jitter (e.g. SCC reassoc) during active transfer.
	 * If pas_mac actually migrated across MACs (mac0 <-> mac1 on DBS/SBS),
	 * retune immediately so opairsharerx0 is never stranded on the old MAC.
	 */
	if (defer_ms &&
	    (cur_pas_mac >= 2 || last_pas_mac < 0 || (int)cur_pas_mac == last_pas_mac) &&
	    (opairshare_coex_transfer_active() ||
	     opairshare_passthru_bulk_active())) {
		pr_info_ratelimited("OPAIRSHAREAUXDBS: deferring same-MAC mon_vdev retune during active transfer (sta_freq=%d pas_mac=%u)\n",
				    atomic_read(&opairshare_aux_last_sta_freq), cur_pas_mac);
		mod_delayed_work(system_wq, &opairshare_aux_dbs_work,
				 msecs_to_jiffies(defer_ms));
		return;
	}
	if (!rtnl_trylock()) {
		if (READ_ONCE(opairshare_aux_forward_enabled))
			mod_delayed_work(system_wq, &opairshare_aux_dbs_work,
					 msecs_to_jiffies(100));
		return;
	}
	mon = opairshare_aux_adapter;
	if (!mon || !opairshare_aux_target ||
	    !READ_ONCE(opairshare_aux_forward_enabled)) {
		rtnl_unlock();
		return;
	}
	target_freq = READ_ONCE(opairshare_aux_freq);
	if (!target_freq)
		target_freq = 5745;
	ret = osif_vdev_sync_trans_start(mon->dev, &sync);
	if (!ret) {
		ctx = WLAN_HDD_GET_MONITOR_CTX_PTR(mon->deflink);
		ctx->freq = 0;
		wlan_hdd_set_mon_chan(mon);
		ctx->freq = target_freq;
		ret = wlan_hdd_set_mon_chan(mon);
		osif_vdev_sync_trans_stop(sync);
		pr_info("OPAIRSHAREAUXDBS: retune mon_vdev=%u freq=%u rc=%d sta_freq=%d\n",
			mon->deflink->vdev_id, target_freq, ret,
			atomic_read(&opairshare_aux_last_sta_freq));
		soc = cds_get_context(QDF_MODULE_ID_SOC);
		if (!ret && soc) {
			uint8_t pas_mac = mon->hdd_ctx
				? policy_mgr_opairshare_pas_mac(mon->hdd_ctx->psoc)
				: 0xff;
			if (pas_mac < 2)
				atomic_set(&opairshare_aux_last_pas_mac, pas_mac);
			opairshare_coexist_sync_lmac(
				soc, pas_mac < 2 ? pas_mac : 0xff, false);
			if (opairshare_aux_native_ring_active())
				opairshare_coexist_rx_probe(soc, 1);
		}
	}
	rtnl_unlock();
}

static int opairshare_aux_resync_set(const char *text, const struct kernel_param *kp)
{
	unsigned int val;
	int ret = kstrtouint(text, 0, &val);
	(void)kp;
	if (ret)
		return ret;
	if (!val)
		return 0;
	mutex_lock(&opairshare_aux_route_lock);
	if (!READ_ONCE(opairshare_aux_flags_owned) ||
	    !READ_ONCE(opairshare_aux_forward_enabled)) {
		mutex_unlock(&opairshare_aux_route_lock);
		return -ENODEV;
	}
	pr_info("OPAIRSHAREAUXDBS: manual/watchdog resync requested\n");
	mod_delayed_work(system_wq, &opairshare_aux_dbs_work, 0);
	mutex_unlock(&opairshare_aux_route_lock);
	return 0;
}
static const struct kernel_param_ops opairshare_aux_resync_ops = {
	.set = opairshare_aux_resync_set,
};
module_param_cb(opairshare_aux_resync, &opairshare_aux_resync_ops, NULL, 0644);
MODULE_PARM_DESC(opairshare_aux_resync,
	"Write 1 to immediately retune auxiliary monitor vdev and re-sync DBS lmac/RX ring");

static int opairshare_aux_count_get(char *buf, const struct kernel_param *kp)
{
	return scnprintf(buf, 32, "%lld\n",
		(long long)atomic64_read((atomic64_t *)kp->arg));
}
static const struct kernel_param_ops opairshare_aux_count_ops = { .get = opairshare_aux_count_get };
module_param_cb(opairshare_aux_seen, &opairshare_aux_count_ops, &opairshare_aux_seen, 0444);
module_param_cb(opairshare_aux_forwarded, &opairshare_aux_count_ops, &opairshare_aux_forwarded, 0444);
module_param_cb(opairshare_aux_dropped, &opairshare_aux_count_ops, &opairshare_aux_dropped, 0444);

#include "wlan_hdd_opairshare_awdl_rx_dedup.h"
#include "wlan_hdd_opairshare_rx_order.h"

bool opairshare_pas_ba_rx(struct sk_buff *skb, u16 rtlen);
extern void opairshare_awdl_sniff_peer_he(const uint8_t *frame, uint32_t len);

static int opairshare_aux_receive(struct sk_buff *skb, struct net_device *dev,
			    struct packet_type *pt, struct net_device *original)
{
	struct sk_buff *copy;
	struct net_device *target = READ_ONCE(opairshare_aux_target);
	uint8_t rt[8];
	uint16_t len;
	if (skb->pkt_type == PACKET_OUTGOING)
		goto out;
	atomic64_inc(&opairshare_aux_seen);
	if (!target || !READ_ONCE(opairshare_aux_forward_enabled) ||
	    !netif_running(target) || skb_copy_bits(skb, 0, rt, sizeof(rt)))
		goto drop;
	len = rt[2] | (rt[3] << 8);
	if (rt[0] || len < 8 || len + 2 > skb->len)
		goto drop;
	if (!skb_is_nonlinear(skb) && skb->len >= len + 43 &&
	    (skb->data[len] & 0xfc) == 0xd0)
		opairshare_awdl_sniff_peer_he(skb->data + len, skb->len - len);
	opairshare_pas_ba_rx(skb, len);
	if (opairshare_awdl_rx_duplicate(skb, target, len))
		goto out;
	if (opairshare_order_receive(skb, target, len))
		goto out;
	copy = skb_clone(skb, GFP_ATOMIC);
	if (!copy)
		goto drop;
	copy->dev = target;
	copy->skb_iif = target->ifindex;
	copy->pkt_type = PACKET_HOST;
	/* Required by the real wonder_rx_monitor_handler, not an IP path. */
	copy->protocol = htons(ETH_P_802_2);
	skb_reset_mac_header(copy);
	atomic64_inc(&opairshare_aux_forwarded);
	netif_rx(copy);
	goto out;
drop:
	atomic64_inc(&opairshare_aux_dropped);
out:
	consume_skb(skb);
	return NET_RX_SUCCESS;
}

static atomic64_t opairshare_wmi_action_fwd = ATOMIC64_INIT(0);
module_param_cb(opairshare_wmi_action_fwd, &opairshare_aux_count_ops,
		&opairshare_wmi_action_fwd, 0444);

void opairshare_aux_inject_mgmt(const uint8_t *frame, uint32_t len,
				uint16_t freq, int8_t rssi)
{
	struct net_device *target;
	struct sk_buff *skb;
	uint8_t *p;
	uint16_t flags;

	if (opairshare_aux_monitor_action_rx() || !frame || len < 28)
		return;
	/* Forward AWDL Vendor Action frames (Category 127, OUI 00:17:f2)
	 * received via WMI_MGMT_RX so awdld stays anchored when
	 * passthru_sta_action_rx=0 keeps FP Action frames (including
	 * ADDBA_RESP) on firmware FW_BUF for hardware TX A-MPDU.
	 */
	if ((frame[0] & 0xfc) != 0xd0 || frame[24] != 127 ||
	    frame[25] != 0x00 || frame[26] != 0x17 || frame[27] != 0xf2)
		return;

	rcu_read_lock();
	target = READ_ONCE(opairshare_aux_target);
	if (!target || !READ_ONCE(opairshare_aux_forward_enabled) ||
	    !netif_running(target)) {
		rcu_read_unlock();
		return;
	}
	skb = netdev_alloc_skb(target, 16 + len);
	if (!skb) {
		rcu_read_unlock();
		return;
	}
	p = skb_put(skb, 16 + len);
	memset(p, 0, 16);
	p[2] = 16;
	/* present = BIT(3) CHANNEL | BIT(5) DBM_ANTSIGNAL = 0x28 */
	p[4] = 0x28;
	p[8] = freq & 0xff;
	p[9] = (freq >> 8) & 0xff;
	flags = (freq >= 5000) ? 0x0140 : 0x00a0;
	p[10] = flags & 0xff;
	p[11] = (flags >> 8) & 0xff;
	p[12] = (uint8_t)rssi;
	memcpy(p + 16, frame, len);
	skb->dev = target;
	skb->skb_iif = target->ifindex;
	skb->pkt_type = PACKET_HOST;
	skb->protocol = htons(ETH_P_802_2);
	skb_reset_mac_header(skb);
	atomic64_inc(&opairshare_wmi_action_fwd);
	netif_rx(skb);
	rcu_read_unlock();
}

static void opairshare_aux_route_stop_locked(void)
{
	struct net_device *old_target;

	WRITE_ONCE(passthru_awdl_rx_ring_select, 0);
	WRITE_ONCE(opairshare_aux_forward_enabled, false);
	old_target = opairshare_aux_target;
	WRITE_ONCE(opairshare_aux_target, NULL);
	cancel_delayed_work(&opairshare_aux_dbs_work);
	atomic_set(&opairshare_aux_last_sta_freq, 0);
	if (opairshare_aux_tap_registered) {
		dev_remove_pack(&opairshare_aux_tap); /* synchronize_net drains callbacks */
		opairshare_aux_tap_registered = false;
		opairshare_aux_tap.dev = NULL;
	} else if (old_target) {
		synchronize_rcu();
	}
	opairshare_order_stop();
	opairshare_awdl_rx_reset();
	if (old_target)
		dev_put(old_target);
}

static void opairshare_aux_route_stop(void)
{
	mutex_lock(&opairshare_aux_route_lock);
	opairshare_aux_route_stop_locked();
	mutex_unlock(&opairshare_aux_route_lock);
}

/* Generic teardown removes routing before either adapter can disappear. */
void opairshare_pas_aux_pre_stop(struct hdd_adapter *adapter)
{
	bool matched = false;

	mutex_lock(&opairshare_aux_route_lock);
	if (adapter == opairshare_aux_adapter || adapter->dev == opairshare_aux_target) {
		opairshare_aux_route_stop_locked();
		matched = true;
	}
	if (adapter == opairshare_aux_adapter) {
		opairshare_aux_adapter = NULL;
		matched = true;
	}
	mutex_unlock(&opairshare_aux_route_lock);
	if (matched)
		cancel_delayed_work_sync(&opairshare_aux_dbs_work);
}

/*
 * Guard against external netdev unregistration (e.g. `iw dev opairsharerx0 del`
 * after a quarantined wondertap stop): detach opairshare_aux_tap from
 * dev->ptype_all under RTNL before netdev_run_todo() asserts
 * BUG_ON(!list_empty(&dev->ptype_all)).
 */
static int opairshare_aux_netdev_event(struct notifier_block *nb,
				       unsigned long event, void *ptr)
{
	struct net_device *dev = netdev_notifier_info_to_dev(ptr);

	(void)nb;
	if (event != NETDEV_UNREGISTER || !dev)
		return NOTIFY_DONE;

	mutex_lock(&opairshare_aux_route_lock);
	if ((opairshare_aux_tap_registered && opairshare_aux_tap.dev == dev) ||
	    (opairshare_aux_adapter && opairshare_aux_adapter->dev == dev) ||
	    opairshare_aux_target == dev) {
		opairshare_aux_route_stop_locked();
		if (opairshare_aux_adapter && opairshare_aux_adapter->dev == dev)
			opairshare_aux_adapter = NULL;
	}
	mutex_unlock(&opairshare_aux_route_lock);
	return NOTIFY_DONE;
}

static struct notifier_block opairshare_aux_netdev_nb = {
	.notifier_call = opairshare_aux_netdev_event,
};
static bool opairshare_aux_netdev_nb_registered;

static void opairshare_aux_register_notifier(void)
{
	if (!opairshare_aux_netdev_nb_registered &&
	    register_netdevice_notifier(&opairshare_aux_netdev_nb) == 0)
		opairshare_aux_netdev_nb_registered = true;
}

static void opairshare_aux_unregister_notifier(void)
{
	if (opairshare_aux_netdev_nb_registered) {
		unregister_netdevice_notifier(&opairshare_aux_netdev_nb);
		opairshare_aux_netdev_nb_registered = false;
	}
}

static void opairshare_aux_abandon_state(void)
{
	opairshare_aux_route_stop();
	cancel_delayed_work_sync(&opairshare_aux_dbs_work);
	WRITE_ONCE(opairshare_aux_flags_owned, false);
	opairshare_aux_saved_flags = 0;
	opairshare_aux_adapter = NULL;
	opairshare_coexist_reset_rxdma(NULL);
}

static int opairshare_aux_stop(struct hdd_context *hdd_ctx)
{
	struct hdd_adapter *mon = opairshare_aux_adapter;
	struct osif_vdev_sync *sync;
	QDF_STATUS status;
	int ret;
	opairshare_aux_route_stop();
	if (!mon) {
		ret = opairshare_aux_restore_flags(hdd_ctx);
		goto drain_dbs;
	}
	ASSERT_RTNL();
	if (opairshare_aux_flags_owned) {
		void *soc = cds_get_context(QDF_MODULE_ID_SOC);

		if (!soc) {
			pr_warn("OPAIRSHARECOEXMON: soc null during aux stop, continuing monitor teardown\n");
		} else {
			/* Keep OTHER_BSS and mvdev live while native reset restores
			 * regular RXDMA filters. Reset after vdev destruction skips
			 * this restoration because mvdev has already disappeared.
			 */
			status = cdp_reset_monitor_mode(soc, OL_TXRX_PDEV_ID, false);
			if (QDF_IS_STATUS_ERROR(status))
				pr_warn("OPAIRSHARECOEXMON: regular_rx_reset failed=%u, continuing monitor teardown\n",
					status);
			else
				pr_info("OPAIRSHARECOEXMON: regular_rx_reset=%u\n", status);
		}
	}
	dev_close(mon->dev);
	ret = osif_vdev_sync_trans_start_wait(mon->dev, &sync);
	if (ret) {
		/* ndo_stop may already have cleared the published pointer. The
		 * still-registered adapter must remain reachable for cleanup.
		 */
		opairshare_aux_adapter = mon;
		pr_err("OPAIRSHAREAUXSTOPFAIL: phase=sync status=%d\n", ret);
		goto drain_dbs;
	}
	status = hdd_stop_adapter(hdd_ctx, mon);
	if (QDF_IS_STATUS_ERROR(status)) {
		opairshare_aux_adapter = mon;
		osif_vdev_sync_trans_stop(sync);
		ret = qdf_status_to_os_return(status);
		goto drain_dbs;
	}
	opairshare_aux_adapter = NULL;
	osif_vdev_sync_unregister(mon->dev);
	osif_vdev_sync_wait_for_ops(sync);
	wlan_hdd_release_intf_addr(hdd_ctx, mon->mac_addr.bytes);
	hdd_deinit_adapter(hdd_ctx, mon, true);
	clear_bit(DEVICE_IFACE_OPENED, &mon->event_flags);
	hdd_close_adapter(hdd_ctx, mon, true);
	osif_vdev_sync_trans_stop(sync);
	osif_vdev_sync_destroy(sync);
	pr_info("OPAIRSHAREAUXSTOP: seen=%lld forwarded=%lld dropped=%lld\n",
		(long long)atomic64_read(&opairshare_aux_seen),
		(long long)atomic64_read(&opairshare_aux_forwarded),
		(long long)atomic64_read(&opairshare_aux_dropped));
	ret = opairshare_aux_restore_flags(hdd_ctx);
	opairshare_coexist_reset_rxdma(cds_get_context(QDF_MODULE_ID_SOC));
drain_dbs:
	/* Never drop RTNL inside ndo_stop/dev_close: releasing RTNL while
	 * __dev_close_many() is iterating dev->close_list lets linkwatch_event
	 * call dev_deactivate() on wonder0, turning close_list into a self-loop
	 * that spins forever with RTNL held. opairshare_aux_dbs_resync_fn()
	 * checks opairshare_aux_forward_enabled (already false) and uses
	 * non-blocking rtnl_trylock(), so cancelling under RTNL cannot deadlock.
	 */
	cancel_delayed_work_sync(&opairshare_aux_dbs_work);
	return ret;
}

static int opairshare_aux_start(struct hdd_context *hdd_ctx,
			  struct hdd_adapter *parent, uint32_t freq)
{
	struct hdd_adapter *mon = NULL;
	struct osif_vdev_sync *sync;
	struct hdd_monitor_ctx *ctx;
	const char *phase = "sync-create";
	int ret;
	bool support;
	if (!passthru_aux_monitor)
		return 0;
	ASSERT_RTNL();
	if (opairshare_aux_adapter)
		return -EBUSY;
	support = ucfg_mlme_is_sta_mon_conc_supported(hdd_ctx->psoc);
	pr_info("OPAIRSHAREAUXCAP: sta_mon=%u freq=%u\n", support, freq);
	if (!support || ucfg_pkt_capture_get_mode(hdd_ctx->psoc) != PACKET_CAPTURE_MODE_DISABLE)
		return -EOPNOTSUPP;
	ret = osif_vdev_sync_create_and_trans(hdd_ctx->parent_dev, &sync);
	if (ret)
		return ret;
	/* Retain the native concurrency guard; false avoids the deliberate
	 * STA disconnect in the ordinary RX-only-monitor creation variant.
	 */
	ret = wlan_hdd_add_monitor_check(hdd_ctx, &mon, "opairsharerx%d", true,
		NET_NAME_UNKNOWN, false);
	if (ret) {
		osif_vdev_sync_trans_stop(sync);
		osif_vdev_sync_destroy(sync);
		return ret;
	}
	/* Match _wlan_hdd_add_virtual_intf: register before ndo_open and
	 * release the creation transaction so ndo_open can start its own.
	 */
	osif_vdev_sync_register(mon->dev, sync);
	osif_vdev_sync_trans_stop(sync);
	opairshare_aux_adapter = mon;
	pr_info("OPAIRSHAREAUXSYNC: phase=registered netdev=%s\n", mon->dev->name);
	phase = "monitor-flags";
	ret = opairshare_aux_set_flags(hdd_ctx);
	if (ret)
		goto fail;
	phase = "dev-open";
	ret = dev_open(mon->dev, NULL);
	if (ret)
		goto fail;
	ret = opairshare_aux_rx_probe("after-open", 0);
	if (ret)
		goto fail;
	phase = "channel-sync";
	ret = osif_vdev_sync_trans_start_wait(mon->dev, &sync);
	if (ret)
		goto fail;
	ctx = WLAN_HDD_GET_MONITOR_CTX_PTR(mon->deflink);
	ctx->freq = freq;
	WRITE_ONCE(opairshare_aux_freq, freq);
	if (READ_ONCE(passthru_aux_wide) && opairshare_passthru_want_wide()) {
		ctx->bandwidth = CH_WIDTH_80MHZ;
		ctx->phy_mode = hdd_cfg_xlate_to_csr_phy_mode(eHDD_DOT11_MODE_11be);
		pr_info("OPAIRSHAREAUXWIDE: mon vdev at 80 MHz EHT to match primary\n");
	} else {
		ctx->bandwidth = CH_WIDTH_20MHZ;
		ctx->phy_mode = hdd_cfg_xlate_to_csr_phy_mode(eHDD_DOT11_MODE_11n);
	}
	phase = "set-channel";
	ret = wlan_hdd_set_mon_chan(mon);
	osif_vdev_sync_trans_stop(sync);
	if (ret)
		goto fail;
	if (policy_mgr_opairshare_sta_coexist_enabled()) {
		uint8_t pas_mac = policy_mgr_opairshare_pas_mac(hdd_ctx->psoc);
		opairshare_coexist_sync_lmac(
			cds_get_context(QDF_MODULE_ID_SOC),
			pas_mac < 2 ? pas_mac : 0xff, false);
	}
	ret = opairshare_aux_rx_probe("after-channel", 0);
	if (ret)
		goto fail;
	ret = opairshare_aux_rx_probe("regular-buffer-live-monitor", 1);
	if (ret)
		goto fail;
	ret = opairshare_aux_rx_probe("monitor-buffer-restored", 2);
	if (ret)
		goto fail;
	mutex_lock(&opairshare_aux_route_lock);
	dev_hold(parent->dev);
	opairshare_aux_target = parent->dev;
	opairshare_aux_tap.type = htons(ETH_P_ALL);
	opairshare_aux_tap.dev = mon->dev;
	opairshare_aux_tap.func = opairshare_aux_receive;
	WRITE_ONCE(opairshare_aux_forward_enabled, true);
	dev_add_pack(&opairshare_aux_tap);
	opairshare_aux_tap_registered = true;
	mutex_unlock(&opairshare_aux_route_lock);
	pr_info("OPAIRSHAREAUXREADY: rx=%s vdev=%u target=%s freq=%u\n",
		mon->dev->name, mon->deflink->vdev_id, parent->dev->name, freq);
	return 0;
fail:
	pr_err("OPAIRSHAREAUXFAIL: phase=%s status=%d\n", phase, ret);
	if (opairshare_aux_stop(hdd_ctx))
		pr_err("OPAIRSHAREAUXFAIL: native monitor cleanup failed\n");
	return ret;
}

static int opairshare_aux_set_freq(struct hdd_adapter *parent, uint32_t freq)
{
	struct hdd_monitor_ctx *ctx;
	struct osif_vdev_sync *sync;
	uint32_t prev_freq;
	int ret;
	if (!opairshare_aux_adapter || opairshare_aux_target != parent->dev)
		return 0;
	WRITE_ONCE(opairshare_aux_forward_enabled, false);
	ret = osif_vdev_sync_trans_start(opairshare_aux_adapter->dev, &sync);
	if (ret) {
		WRITE_ONCE(opairshare_aux_forward_enabled, true);
		return ret;
	}
	ctx = WLAN_HDD_GET_MONITOR_CTX_PTR(opairshare_aux_adapter->deflink);
	prev_freq = ctx->freq;
	ctx->freq = freq;
	ret = wlan_hdd_set_mon_chan(opairshare_aux_adapter);
	if (ret)
		ctx->freq = prev_freq;
	else
		WRITE_ONCE(opairshare_aux_freq, freq);
	osif_vdev_sync_trans_stop(sync);
	WRITE_ONCE(opairshare_aux_forward_enabled, true);
	return ret;
}
#else
bool opairshare_aux_monitor_regular_rx(void) { return false; }
bool opairshare_aux_monitor_action_rx(void) { return false; }
bool opairshare_pas_discovery_actions(void) { return false; }
bool opairshare_aux_monitor_coexist_owned(void) { return false; }
bool opairshare_aux_adapter_present(void) { return false; }
bool opairshare_aux_native_ring_active(void) { return false; }
void opairshare_aux_schedule_dbs_resync(uint32_t sta_freq) { (void)sta_freq; }
void opairshare_pas_aux_pre_stop(struct hdd_adapter *adapter) { }
static void opairshare_aux_register_notifier(void) { }
static void opairshare_aux_unregister_notifier(void) { }
static void opairshare_aux_abandon_state(void) { }
static int opairshare_aux_start(struct hdd_context *hdd_ctx, struct hdd_adapter *parent, uint32_t freq) { return 0; }
static int opairshare_aux_stop(struct hdd_context *hdd_ctx) { return 0; }
static int opairshare_aux_set_freq(struct hdd_adapter *parent, uint32_t freq) { return 0; }
#endif
