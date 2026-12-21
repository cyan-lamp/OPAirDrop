/*
 * Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
 * SPDX-License-Identifier: ISC
 */

#include <linux/module.h>
#include <linux/moduleparam.h>
#include <linux/atomic.h>
#include <linux/spinlock.h>
#include <wlan_hdd_wondertap.h>
#include <wlan_hdd_main.h>
#include <osif_psoc_sync.h>
#include <osif_vdev_sync.h>
#include <wlan_hdd_regulatory.h>
#include <wlan_hdd_power.h>

/* Diagnostic: skip the STA+PASSTHRU concurrency policy check so the
 * wondertap interface can be opened while a STA connection is up.
 * Default 0 == original behaviour (refuse with -EPERM).
 */
static bool passthru_awdl_allow_concurrent;
module_param(passthru_awdl_allow_concurrent, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_allow_concurrent,
	"Diagnostic: allow opening wondertap while STA is connected");

bool passthru_awdl_auto_rate = true;
module_param(passthru_awdl_auto_rate, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_auto_rate,
	"Unlock WCN7861 hardware Smart RC (WMI_FIXED_RATE_NONE=0xff) instead of locking fixed TX rate");
#include <wlan_hdd_object_manager.h>
#include <wlan_hdd_packet_filter_api.h>
#include <wlan_dp_ucfg_api.h>
#include <wlan_vdev_mgr_api.h>
#include <wlan_fwol_ucfg_api.h>
#include <wma_api.h>
#include "cds_api.h"
#include "cdp_txrx_ctrl.h"
#include "cdp_txrx_mon.h"

/* The shipped qca_cld3_peach_v2.ko exports this, but no source in the build
 * tree defines it: modpost fails with "opairshare_passthru_monitor_active
 * undefined" as soon as the tree is rebuilt from the mirrored sources.  The
 * shipped body is a single byte load of a .bss flag (0xaf90 in
 * qca_cld3_peach_v2.ko: `adrp x8, 0xa000; ldrb w0, [x8]; ret`) and nothing in
 * the tree ever writes that flag, so "never active" is what the shipped module
 * does at runtime.  Keep the out-of-line definition so the module's symbol list
 * stays identical, and make the answer explicit instead of reading a flag that
 * does not exist here.
 */
bool opairshare_passthru_monitor_active(void)
{
	return false;
}

static void wt_reset_diagnostic_monitor_rx(void)
{
	void *soc;
	int status;

	if (!opairshare_passthru_monitor_active())
		return;
	soc = cds_get_context(QDF_MODULE_ID_SOC);
	if (!soc)
		return;
	status = cdp_reset_monitor_mode(soc, OL_TXRX_PDEV_ID, false);
	pr_err("OPAIRSHAREMONSTOP: filter_reset_status=%d\n", status);
}


static bool passthru_dry_run;
module_param(passthru_dry_run, bool, 0644);
static bool passthru_ht;
module_param(passthru_ht, bool, 0644);
MODULE_PARM_DESC(passthru_ht, "Diagnostic: use HT instead of EHT for passthru");
/* Route the passthru channel change through 11ac.  Needed because SME rejects
 * any width above 40 MHz for an 11n session, which is why every 80 MHz request
 * came back -EOPNOTSUPP before the radio was ever asked.  It applies to the
 * runtime change path always, and to the vdev START only when the request is
 * itself 80 MHz or wider -- the 20/40 MHz bring-up keeps the shipped 11n/11be
 * choice untouched.
 */
/* Enable the wide-channel profile: allow a passthru channel change wider than
 * 40 MHz, i.e. the exclusive-radio 80 MHz bring-up.  The name is historical --
 * the path no longer asks for 11ac (it asks for 11be, which is what produces
 * `chanmode 26 (11BE_EHT80)`); the flag survives because it is the switch that
 * bypasses the concurrency gate in wlan_hdd_set_wondertap_channel().
 */
static bool passthru_chan_11ac;
module_param(passthru_chan_11ac, bool, 0644);
MODULE_PARM_DESC(passthru_chan_11ac,
	"Allow the wide (80 MHz) passthru channel change; phy mode stays 11be");
static bool passthru_ndi_fw_authorize;
module_param(passthru_ndi_fw_authorize, bool, 0644);
MODULE_PARM_DESC(passthru_ndi_fw_authorize,
                "Diagnostic: firmware authorize PAS/NDI self peer");

unsigned int opairshare_passthru_diag_flags(void)
{
	return (READ_ONCE(passthru_ht) ? 1 : 0) | (READ_ONCE(passthru_dry_run) ? 2 : 0);
}

/* Bandwidth of the most recent passthru channel request, in qdf_wondertap_rate_bw_t
 * units. The vdev-start hook in target_if_vdev_mgr_tx_ops.c needs it because the
 * start command carries no width of its own: firmware derives the width from
 * phy_mode, and the bits below are the only place that knows whether this bring-up
 * was asked to be wide.
 */
static unsigned int opairshare_wt_req_bw;

bool opairshare_passthru_want_wide(void)
{
	return READ_ONCE(opairshare_wt_req_bw) >= WONDERTAP_RATE_BW_80;
}


/* Native PAS/NDI management TX lifecycle; opt-in, disabled by default. */
int opairshare_pas_mgmt_xmit(struct sk_buff *skb, struct wlan_objmgr_vdev *vdev, struct net_device *dev);
int opairshare_pas_mgmt_start(struct wlan_objmgr_vdev *vdev, uint16_t freq);
int opairshare_pas_mgmt_pause(uint8_t id);
int opairshare_pas_channel_begin(uint8_t id, uint16_t freq, u64 *cookie);
int opairshare_pas_channel_end(uint8_t id, u64 cookie, uint16_t freq, int error);
void opairshare_pas_mgmt_resume(uint8_t id, uint16_t freq);
int opairshare_pas_mgmt_stop(uint8_t id);
/* Post-firmware-crash teardown: release software refs without WMI round trips. */
void opairshare_pas_mgmt_abandon(uint8_t id);
int opairshare_pas_rx_auto_start(u8 id, u16 freq, unsigned int bandwidth);
int opairshare_pas_rx_fixed_channel(u8 id, u16 freq, unsigned int bandwidth);
void opairshare_pas_rx_note_bandwidth(unsigned int bandwidth);
int opairshare_pas_rx_setup_abort(u8 id);
int opairshare_pas_rx_session_retire(u8 id);

#include "wlan_hdd_opairshare_aux_rx.h"

static struct hdd_wondertap_context *g_wt_ctx;
static bool opairshare_wt_hot_suspended;
static qdf_wondertap_init_params_t opairshare_wt_saved_params;
static bool opairshare_wt_saved_params_valid;
static DEFINE_SPINLOCK(wt_event_lock);
static struct hdd_wondertap_context *wt_event_ctx;

static void wt_publish_event_ctx(struct hdd_wondertap_context *ctx)
{
	unsigned long flags;
	spin_lock_irqsave(&wt_event_lock, flags);
	wt_event_ctx = ctx;
	spin_unlock_irqrestore(&wt_event_lock, flags);
}

static enum phy_ch_width
__wlan_hdd_convert_wt_bandwidth_to_phy_ch_width(qdf_wondertap_rate_bw_t bw)
{
	switch (bw) {
	case WONDERTAP_RATE_BW_20:
		return CH_WIDTH_20MHZ;
	case WONDERTAP_RATE_BW_40:
		return CH_WIDTH_40MHZ;
	case WONDERTAP_RATE_BW_80:
		return CH_WIDTH_80MHZ;
	case WONDERTAP_RATE_BW_160:
		return CH_WIDTH_160MHZ;
	case WONDERTAP_RATE_BW_320:
		return CH_WIDTH_320MHZ;
	default:
		hdd_err("Incorrect bandwidth value:%d", bw);
		return CH_WIDTH_INVALID;
	};
}

static enum hw_mode_bandwidth
wlan_hdd_wondertap_bw_to_hw_mode_bw(qdf_wondertap_rate_bw_t bw)
{
	switch (bw) {
	case WONDERTAP_RATE_BW_20:
		return HW_MODE_20_MHZ;
	case WONDERTAP_RATE_BW_40:
		return HW_MODE_40_MHZ;
	case WONDERTAP_RATE_BW_80:
		return HW_MODE_80_MHZ;
	case WONDERTAP_RATE_BW_160:
		return HW_MODE_160_MHZ;
	case WONDERTAP_RATE_BW_320:
		return HW_MODE_320_MHZ;
	default:
		return HW_MODE_BW_NONE;
	}
}


static bool passthru_sta_force_dbs = true;
module_param(passthru_sta_force_dbs, bool, 0644);
MODULE_PARM_DESC(passthru_sta_force_dbs,
	"Proactive native DBS/SBS request for STA plus PASSTHRU (ch149/ch44) coexist");

static void opairshare_trace_sta_hw(struct hdd_context *hdd_ctx, const char *phase)
{
	struct policy_mgr_hw_mode_params mode = {0};
	struct hdd_adapter *sta = hdd_get_adapter(hdd_ctx, QDF_STA_MODE);
	uint8_t sta_mac = 255;
	QDF_STATUS status;

	if (!policy_mgr_opairshare_sta_coexist_enabled())
		return;
	status = policy_mgr_get_current_hw_mode(hdd_ctx->psoc, &mode);
	if (sta)
		policy_mgr_get_mac_id_by_session_id(hdd_ctx->psoc,
			sta->deflink->vdev_id, &sta_mac);
	pr_info("OPAIRSHARECOEXHW: phase=%s status=%u offload=%u dbs=%u sbs=%u sta_mac=%u mac0_bw=%u mac1_bw=%u\n",
		phase, status, policy_mgr_is_hwmode_offload_enabled(hdd_ctx->psoc),
		mode.dbs_cap, mode.sbs_cap, sta_mac, mode.mac0_bw, mode.mac1_bw);
}

static int opairshare_prepare_sta_dbs(struct hdd_context *hdd_ctx,
			      struct hdd_adapter *adapter, uint32_t freq)
{
	uint32_t sta_freq[MAX_NUMBER_OF_CONC_CONNECTIONS] = {0};
	QDF_STATUS status;

	opairshare_trace_sta_hw(hdd_ctx, "before");
	if (!passthru_sta_force_dbs)
		return 0;
	if ((freq != 5745 && freq != 5220) ||
	    !policy_mgr_opairshare_sta_pcl_override(hdd_ctx->psoc, PM_PASSTHRU_MODE) ||
	    !policy_mgr_opairshare_sta_freq_allowed(hdd_ctx->psoc, PM_PASSTHRU_MODE, freq))
		return 0;
	if (policy_mgr_get_mode_specific_conn_info(hdd_ctx->psoc,
		sta_freq, NULL, PM_STA_MODE) != 1)
		return 0;
	/* Phase 2: if STA is already on an SBS-capable channel alongside
	 * PASSTHRU (ch 149 / 5745 MHz or ch 44 / 5220 MHz), proactively
	 * request PM_SBS when supported.
	 */
	if (policy_mgr_opairshare_is_full_coexist() &&
	    policy_mgr_is_hw_sbs_capable(hdd_ctx->psoc) &&
	    policy_mgr_are_sbs_chan(hdd_ctx->psoc, sta_freq[0], freq)) {
		if (policy_mgr_is_current_hwmode_sbs(hdd_ctx->psoc))
			return 0;
		status = policy_mgr_reset_connection_update(hdd_ctx->psoc);
		if (QDF_IS_STATUS_ERROR(status))
			return qdf_status_to_os_return(status);
		status = policy_mgr_next_actions(hdd_ctx->psoc,
			adapter->deflink->vdev_id, PM_SBS,
			POLICY_MGR_UPDATE_REASON_SET_OPER_CHAN,
			POLICY_MGR_DEF_REQ_ID);
		pr_info("OPAIRSHARECOEXSBS: submit=%u sta_freq=%u\n",
			status, sta_freq[0]);
		if (status == QDF_STATUS_SUCCESS) {
			status = policy_mgr_wait_for_connection_update(
				hdd_ctx->psoc);
			if (QDF_IS_STATUS_ERROR(status))
				return qdf_status_to_os_return(status);
		}
		opairshare_trace_sta_hw(hdd_ctx, "after-sbs");
		return 0;
	}
	if (sta_freq[0] < 2412 || sta_freq[0] > 2484)
		return 0;
	if (policy_mgr_is_current_hwmode_dbs(hdd_ctx->psoc))
		return 0;
	if (!policy_mgr_is_hw_dbs_capable(hdd_ctx->psoc))
		return -EOPNOTSUPP;
	status = policy_mgr_reset_connection_update(hdd_ctx->psoc);
	if (QDF_IS_STATUS_ERROR(status))
		return qdf_status_to_os_return(status);
	/* Native action selects a firmware-advertised mode/index and NSS/BW.
	 * Do not invent a firmware index or claim submission is completion.
	 */
	status = policy_mgr_next_actions(hdd_ctx->psoc,
		adapter->deflink->vdev_id, PM_DBS,
		POLICY_MGR_UPDATE_REASON_SET_OPER_CHAN, POLICY_MGR_DEF_REQ_ID);
	pr_info("OPAIRSHARECOEXDBS: submit=%u sta_freq=%u\n", status, sta_freq[0]);
	if (status == QDF_STATUS_SUCCESS) {
		status = policy_mgr_wait_for_connection_update(hdd_ctx->psoc);
		if (QDF_IS_STATUS_ERROR(status))
			return qdf_status_to_os_return(status);
	} else if (status != QDF_STATUS_E_ALREADY) {
		return qdf_status_to_os_return(status);
	}
	opairshare_trace_sta_hw(hdd_ctx, "after-dbs");
	if (!policy_mgr_is_current_hwmode_dbs(hdd_ctx->psoc))
		return -EIO;
	return 0;
}

static QDF_STATUS
__wlan_hdd_set_wondertap_channel(struct hdd_context *hdd_ctx,
				 struct hdd_adapter *adapter,
				 const qdf_wondertap_set_freq_params_t *params,
				 bool runtime_retune)
{
	struct channel_change_req req = {0};
	struct ch_params ch_params = {0};
	enum phy_ch_width ch_width;
	cdp_config_param_type val;
	QDF_STATUS status;
	u64 cookie;
	int ret;
	const char *phase = "validate";

	/* Reject invalid input before closing the existing transmit gate. */
	ch_width =
	     __wlan_hdd_convert_wt_bandwidth_to_phy_ch_width(params->bandwidth);
	if (ch_width == CH_WIDTH_INVALID)
		return QDF_STATUS_E_INVAL;
	ret = hdd_validate_channel_and_bandwidth(adapter, params->freq,
						 0, ch_width);
	if (ret)
		return QDF_STATUS_E_INVAL;
	ret = opairshare_pas_rx_fixed_channel(adapter->deflink->vdev_id,
			params->freq, params->bandwidth);
	if (ret < 0)
		return qdf_status_from_os_return(ret);
	if (ret == 1)
		return QDF_STATUS_SUCCESS; /* Exact no-op, existing radio/filter retained. */
	/* Read back by the vdev-start hook, which has no width of its own.
	 * Only publish after channel/width validation succeeds.
	 */
	WRITE_ONCE(opairshare_wt_req_bw, (unsigned int)params->bandwidth);

	req.vdev_id = adapter->deflink->vdev_id;
	req.target_chan_freq = params->freq;
	req.ch_width = ch_width;
	ch_params.ch_width = req.ch_width;
	wlan_reg_set_channel_params_for_pwrmode(hdd_ctx->pdev,
						req.target_chan_freq, 0,
						&ch_params,
						REG_CURRENT_PWR_MODE);
	req.sec_ch_offset = ch_params.sec_ch_offset;
	req.center_freq_seg0 = ch_params.center_freq_seg0;
	req.center_freq_seg1 = ch_params.center_freq_seg1;
	/* The dot11 mode has to agree with the requested width: SME refuses
	 * anything above 40 MHz for an 11n session, and an 11n vdev carrying
	 * center 5775 came up with the tap UP but wonder0 stuck at NO-CARRIER --
	 * firmware will not join an 80 MHz IBSS under HT20 (measured 2026-11-20).
	 *
	 * The target shape here is 802.11be / EHT80, not VHT80. Asking for
	 * eCSR_DOT11_MODE_11be with an 80 MHz request is what LIM turns into
	 * `chanmode 26 (11BE_EHT80), center_chan 5775, Tx SS 2`, i.e. exactly the
	 * start the chip accepts. This branch used to ask for 11ac instead, which
	 * replaced that EHT80 start with a VHT80 one and gained nothing: the
	 * 126.8 MB / 1.28 MB/s run of 2026-11-20 was taken on the 11be shape.
	 *
	 * The 20/40 MHz profile keeps the 11n/11be choice this stack has always
	 * used. `passthru_chan_11ac` still gates the wide path -- it is what
	 * bypasses the concurrency check in wlan_hdd_set_wondertap_channel() --
	 * but it no longer decides the phy mode.
	 */
	if (READ_ONCE(passthru_chan_11ac) &&
	    (runtime_retune || params->bandwidth >= WONDERTAP_RATE_BW_80)) {
		sme_fill_channel_change_request(hdd_ctx->mac_handle, &req,
						eCSR_DOT11_MODE_11be);
		/* The fill cannot make the request 11be by itself: it runs
		 * sme_get_network_params(), which answers with the mode of an
		 * existing session (11n here) via
		 * csr_roam_get_phy_mode_band_for_bss(). Measured 2026-11-20 --
		 * without this line an 80 MHz bring-up still reached firmware as
		 * `chanmode 5 (11NG_HT20), center_chan 5775`, the tap came up and
		 * wonder0 stayed NO-CARRIER. LIM derives the vdev phy_mode from
		 * this field through wma_chan_phy_mode(), and 11be + 80 MHz is
		 * what makes it EHT80 rather than VHT80.
		 */
		req.dot11mode = eCSR_DOT11_MODE_11be;
	} else
		sme_fill_channel_change_request(hdd_ctx->mac_handle, &req,
					passthru_ht ? eCSR_DOT11_MODE_11n :
					eCSR_DOT11_MODE_11be);
	status = qdf_event_reset(&g_wt_ctx->wondertap_vdev_event);
	if (QDF_IS_STATUS_ERROR(status))
		return status;

	ret = opairshare_pas_channel_begin(req.vdev_id, params->freq, &cookie);
	if (ret)
		return qdf_status_from_os_return(ret);
	/* A failed hardware-mode request may already have changed radio state.
	 * All failures from here require Stop/rebuild, never blind resume.
	 */
	phase = "native-dbs";
	ret = opairshare_prepare_sta_dbs(hdd_ctx, adapter, params->freq);
	if (ret) {
		status = qdf_status_from_os_return(ret);
		goto failed;
	}
	phase = "hw-mode";
	if (wlan_hdd_change_hw_mode_for_given_chnl(adapter, params->freq,
						   POLICY_MGR_UPDATE_REASON_SET_OPER_CHAN)) {
		status = QDF_STATUS_E_FAILURE;
		goto failed;
	}
	if (ucfg_scan_get_pdev_status(hdd_ctx->pdev) != SCAN_NOT_IN_PROGRESS)
		wlan_abort_scan(hdd_ctx->pdev,
				wlan_objmgr_pdev_get_pdev_id(hdd_ctx->pdev),
				INVAL_VDEV_ID, INVAL_SCAN_ID, true);
	phase = "submit";
	status = sme_send_channel_change_req(hdd_ctx->mac_handle, &req);
	if (QDF_IS_STATUS_ERROR(status))
		goto failed;
	phase = "response";
	status = qdf_wait_for_event_completion(&g_wt_ctx->wondertap_vdev_event,
					       WLAN_WONDERTAP_VDEV_OP_TIMEOUT_MS);
	if (QDF_IS_STATUS_ERROR(status))
		goto failed;
	if (!READ_ONCE(g_wt_ctx->vdev_is_up)) {
		status = QDF_STATUS_E_FAILURE;
		goto failed;
	}
	phase = "aux-rx";
	ret = opairshare_aux_set_freq(adapter, params->freq);
	if (ret) {
		status = qdf_status_from_os_return(ret);
		goto failed;
	}
	/* Publish metadata only after both native and auxiliary paths agree. */
	val.cdp_passthru_vdev_freq = params->freq;
	cdp_txrx_set_vdev_param(cds_get_context(QDF_MODULE_ID_SOC),
				adapter->deflink->vdev_id,
				CDP_VDEV_SET_PASSTHRU_FREQ, val);
	ret = opairshare_pas_channel_end(req.vdev_id, cookie, params->freq, 0);
	if (!ret)
		opairshare_pas_rx_note_bandwidth(params->bandwidth);
	return qdf_status_from_os_return(ret);
failed:
	ret = opairshare_pas_channel_end(req.vdev_id, cookie, params->freq,
				      qdf_status_to_os_return(status));
	hdd_err("OPAIRSHARECHANNELFAIL: vdev=%u phase=%s status=%d end=%d; Stop/rebuild required",
		req.vdev_id, phase, status, ret);
	return status;
}

static WMI_RATE_PREAMBLE
wlan_hdd_convert_wonder_preamble_to_wmi(qdf_wondertap_rate_preamble_t preamble)
{
	switch (preamble) {
	case WONDERTAP_RATE_PREAMBLE_HT:
		return WMI_RATE_PREAMBLE_HT;
	case WONDERTAP_RATE_PREAMBLE_VHT:
		return WMI_RATE_PREAMBLE_VHT;
	case WONDERTAP_RATE_PREAMBLE_HE:
		return WMI_RATE_PREAMBLE_HE;
	case WONDERTAP_RATE_PREAMBLE_EHT:
		return WMI_RATE_PREAMBLE_EHT;
	case WONDERTAP_RATE_PREAMBLE_LEGACY:
	default:
		return WMI_RATE_PREAMBLE_CCK;
	}
}

static int
__wlan_hdd_wondertap_set_fixed_tx_rate(struct hdd_adapter *adapter,
				       const qdf_wondertap_tx_rate_params_t *params)
{
	WMI_RATE_PREAMBLE preamble;
	uint32_t rate_code;
	uint8_t gi;
	int ret;

	if (READ_ONCE(passthru_awdl_auto_rate)) {
		rate_code = WMI_FIXED_RATE_NONE;
	} else {
		preamble = wlan_hdd_convert_wonder_preamble_to_wmi(params->preamble);
		rate_code = hdd_assemble_rate_code(preamble, params->nss - 1,
						   params->mcs);
	}

	ret = wma_cli_set_command(adapter->deflink->vdev_id,
				  wmi_vdev_param_fixed_rate,
				  rate_code, VDEV_CMD);
	if (ret)
		hdd_err("Set fixed tx rate for wondertap failed:%d", ret);

	switch (params->gi) {
	case WONDERTAP_RATE_GI_SHORT:
		gi = 1;
		break;
	case WONDERTAP_RATE_GI_1_6_US:
		gi = 2;
		break;
	case WONDERTAP_RATE_GI_3_2_US:
		gi = 3;
		break;
	case WONDERTAP_RATE_GI_DEFAULT:
	case WONDERTAP_RATE_GI_0_8_US:
	default:
		gi = 0;
		break;
	}

	if (!READ_ONCE(passthru_awdl_auto_rate)) {
		ret = wma_cli_set_command(adapter->deflink->vdev_id,
					  wmi_vdev_param_sgi,
					  gi, VDEV_CMD);
		if (ret)
			hdd_err("Set GI for wondertap failed:%d", ret);

		if (params->nss >= 1 && params->nss <= 2) {
			ret = wma_cli_set_command(adapter->deflink->vdev_id,
						  wmi_vdev_param_nss,
						  params->nss, VDEV_CMD);
			if (ret)
				hdd_err("Set NSS for wondertap failed:%d", ret);
		}

		ret = wma_cli_set_command(adapter->deflink->vdev_id,
					  wmi_vdev_param_chwidth,
					  params->bw, VDEV_CMD);
		if (ret)
			hdd_err("Set rate bw for wondertap failed:%d", ret);
	}

	pr_info("OPAIRSHARERATE: vdev=%u auto=%u fixed_rate=0x%x bw=%u nss=%u gi=%u\n",
		adapter->deflink->vdev_id, READ_ONCE(passthru_awdl_auto_rate),
		rate_code, params->bw, params->nss, gi);

	return ret;
}

static
void __wlan_hdd_destroy_wondertap_intf(struct hdd_context *hdd_ctx,
				       struct hdd_adapter *adapter)
{
	/* The aux RX route holds a dev_hold() on the parent netdev for as long
	 * as it is installed.  Releasing it here covers every teardown path --
	 * normal stop, create failure, and the SSR force-cleanup done by
	 * wlan_hdd_wondertap_unregister_ops -- because that path never calls
	 * opairshare_aux_stop().  A leftover reference is exactly what makes
	 * unregister_netdevice() spin forever on "waiting for wondertap0 to
	 * become free. Usage count = 2".  The call is idempotent: once the
	 * target pointer is NULL the route stop does nothing.
	 */
	opairshare_pas_aux_pre_stop(adapter);
	/* Idempotent: a no-op once the flow-control bind has been forgotten or
	 * abandoned.  Covers the teardown paths that never reach
	 * opairshare_pas_mgmt_stop() -- notably create-failure, where a frame
	 * can already have been accepted between start and the failure.
	 */
	opairshare_pas_mgmt_abandon(adapter->deflink->vdev_id);
	wt_publish_event_ctx(NULL);
	hdd_close_adapter(hdd_ctx, adapter, true);
}

static struct hdd_adapter *
__wlan_hdd_create_wondertap_intf(struct hdd_context *hdd_ctx,
				 void **handle,
				 const qdf_wondertap_init_params_t *params)
{
	struct hdd_adapter_create_param create_params = {0};
	struct hdd_adapter *adapter;
	uint8_t mac_addr[QDF_MAC_ADDR_SIZE];

	create_params.num_sessions = 1;

	qdf_mem_copy(mac_addr, params->mac_addr, QDF_MAC_ADDR_SIZE);

	adapter = hdd_open_adapter(hdd_ctx, QDF_PASSTHRU_MODE, "wondertap%d",
				   mac_addr, NET_NAME_UNKNOWN, true,
				   &create_params);

	return adapter;
}

static atomic_t opairshare_passthru_active_flag = ATOMIC_INIT(0);

bool opairshare_passthru_is_active(void)
{
	return atomic_read(&opairshare_passthru_active_flag) != 0;
}
EXPORT_SYMBOL_GPL(opairshare_passthru_is_active);

static
int __wlan_hdd_stop_wondertap_intf(struct hdd_context *hdd_ctx,
				   struct hdd_adapter *adapter,
				   bool keep_netdev_up)
{
	QDF_STATUS status;

	atomic_set(&opairshare_passthru_active_flag, 0);
	wlan_hdd_netif_queue_control(adapter,
				     WLAN_STOP_ALL_NETIF_QUEUE_N_CARRIER,
				     WLAN_CONTROL_PATH);
	netif_tx_disable(adapter->dev);

	ASSERT_RTNL();

	{
		int ret = opairshare_pas_mgmt_stop(adapter->deflink->vdev_id);
		if (ret) {
			opairshare_aux_route_stop();
			if (opairshare_aux_stop(hdd_ctx))
				hdd_warn("opairshare_aux_stop failed during mgmt_stop error %d", ret);
			return ret;
		}
	}

	{
		int ret = opairshare_aux_stop(hdd_ctx);
		if (ret)
			return ret;
	}

	wt_reset_diagnostic_monitor_rx();
	/* Keep wondertap0 IFF_UP during hot-suspend so wonder.ko's NETDEV_DOWN
	 * SSR notifier does not tear down wonder0 and wondertap0.
	 */
	if (!keep_netdev_up)
		dev_close(adapter->dev);

	status = qdf_event_reset(&g_wt_ctx->wondertap_vdev_event);
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("wondertap vdev up event reset failed:%d", status);
		goto done;
	}

	sme_delete_pe_session(hdd_ctx->mac_handle, adapter->deflink->vdev_id,
			      QDF_PASSTHRU_MODE);

	status = qdf_wait_for_event_completion(&g_wt_ctx->wondertap_vdev_event,
					       WLAN_WONDERTAP_VDEV_OP_TIMEOUT_MS);
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("wondertap vdev teardown failed:%d", status);
		goto done;
	}

	policy_mgr_decr_session_set_pcl(hdd_ctx->psoc, QDF_PASSTHRU_MODE,
					adapter->deflink->vdev_id);

	status = hdd_stop_adapter(hdd_ctx, adapter);
	if (QDF_IS_STATUS_ERROR(status))
		goto done;
	hdd_deinit_adapter(hdd_ctx, adapter, true);
	clear_bit(DEVICE_IFACE_OPENED, &adapter->event_flags);
	atomic_set(&opairshare_passthru_active_flag, 0);
	ucfg_dp_bus_bw_compute_timer_try_stop(hdd_ctx->psoc);

	ucfg_fwol_configure_global_params(hdd_ctx->psoc, hdd_ctx->pdev);

	wma_enable_disable_imps(hdd_ctx->pdev->pdev_objmgr.wlan_pdev_id, 1);

	if (!hdd_is_any_interface_open(hdd_ctx))
		hdd_psoc_idle_timer_start(hdd_ctx);

done:
	return qdf_status_to_os_return(status);
}

static
int __wlan_hdd_start_wondertap_intf(struct hdd_context *hdd_ctx,
				    struct hdd_adapter *adapter,
				    const qdf_wondertap_init_params_t *params)
{
	struct wlan_objmgr_vdev *vdev = NULL;
	struct ol_txrx_desc_type txrx_desc = {0};
	struct hdd_adapter *sta_adapter;
	struct wlan_hdd_link_info *sta_link_info;
	enum phy_ch_width ch_width;
	QDF_STATUS status;
	int ret;
	bool session_added = false;
	bool mgmt_started = false;
	bool aux_started = false;

	ret = hdd_start_adapter(adapter, true);
	if (ret) {
		hdd_err("Failed to start wondertap adapter %d", ret);
		return ret;
	}
	g_wt_ctx->vdev_id = adapter->deflink->vdev_id;
	wt_publish_event_ctx(g_wt_ctx);
	set_bit(DEVICE_IFACE_OPENED, &adapter->event_flags);

	if (!READ_ONCE(passthru_awdl_allow_concurrent) &&
	    !policy_mgr_allow_concurrency(hdd_ctx->psoc,
					  PM_PASSTHRU_MODE,
					  params->channel.freq,
					  wlan_hdd_wondertap_bw_to_hw_mode_bw(params->channel.bandwidth),
					  0, adapter->deflink->vdev_id)) {
		ret = -EPERM;
		goto stop_adapter;
	}

	vdev = hdd_objmgr_get_vdev_by_user(adapter->deflink, WLAN_DP_ID);
	if (!vdev) {
		ret = -EINVAL;
		goto stop_adapter;
	}

	status = wlan_vdev_mgr_set_param_bssid(vdev, &params->bssid[0]);
	if (QDF_IS_STATUS_ERROR(status)) {
		ret = qdf_status_to_os_return(status);
		goto stop_adapter;
	}

	status = sme_create_pe_session(hdd_ctx->mac_handle,
				       adapter->mac_addr.bytes,
				       adapter->deflink->vdev_id,
				       QDF_PASSTHRU_MODE);
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("pe session create failed:%d", status);
		ret = qdf_status_to_os_return(status);
		goto stop_adapter;
	}

	/* Disable Roaming on all adapters before doing channel change */
	wlan_hdd_set_roaming_state(adapter->deflink, RSO_PASSTHRU_SET_CHANNEL,
				   false);

	status = __wlan_hdd_set_wondertap_channel(hdd_ctx, adapter,
						  &params->channel, false);
	if (QDF_IS_STATUS_ERROR(status)) {
		ret = qdf_status_to_os_return(status);
		goto delete_pe_session;
	}

	ret = __wlan_hdd_wondertap_set_fixed_tx_rate(adapter, &params->tx_rate);
	if (ret)
		goto delete_pe_session;

	sme_set_vdev_sw_retry(adapter->deflink->vdev_id,
			      params->data_retry_limit,
			      WMI_VDEV_CUSTOM_SW_RETRY_TYPE_AGGR);

	sme_set_vdev_sw_retry(adapter->deflink->vdev_id,
			      params->mgmt_retry_limit,
			      WMI_VDEV_CUSTOM_SW_RETRY_TYPE_NONAGGR);

	policy_mgr_incr_active_session(hdd_ctx->psoc, QDF_PASSTHRU_MODE,
				       adapter->deflink->vdev_id,
				       true);
	session_added = true;

	status = ucfg_dp_passthrough_register_txrx_ops(vdev);
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("wondertap tx/rx ops register failed:%d", status);
		ret = qdf_status_to_os_return(status);
		goto delete_pe_session;
	}

	{
		const uint8_t *reg_mac = adapter->mac_addr.bytes;

		qdf_mem_copy(txrx_desc.peer_addr.bytes, reg_mac,
			     QDF_MAC_ADDR_SIZE);
		txrx_desc.is_qos_enabled = 1;
		ch_width =
			__wlan_hdd_convert_wt_bandwidth_to_phy_ch_width(params->channel.bandwidth);
		txrx_desc.bw = hdd_convert_ch_width_to_cdp_peer_bw(ch_width);

		status = cdp_peer_register(hdd_ctx->psoc->dp_handle,
					   OL_TXRX_PDEV_ID, &txrx_desc);
		if (QDF_IS_STATUS_ERROR(status)) {
			/* WMI_VDEV_TYPE_STA has no self-peer; fall back to BSSID peer. */
			reg_mac = params->bssid;
			qdf_mem_copy(txrx_desc.peer_addr.bytes, reg_mac,
				     QDF_MAC_ADDR_SIZE);
			status = cdp_peer_register(hdd_ctx->psoc->dp_handle,
						   OL_TXRX_PDEV_ID, &txrx_desc);
		}
		if (QDF_IS_STATUS_ERROR(status)) {
			hdd_err("peer registration failed for wondertap:%d", status);
			ret = qdf_status_to_os_return(status);
			goto delete_pe_session;
		}

		ucfg_fwol_set_ilp_config(hdd_ctx->psoc, hdd_ctx->pdev, 0);

		if (wma_enable_disable_imps(hdd_ctx->pdev->pdev_objmgr.wlan_pdev_id, 0))
			hdd_err("IMPS feature disable failed");

		sta_adapter = hdd_get_adapter(hdd_ctx, QDF_STA_MODE);
		if (sta_adapter) {
			hdd_adapter_for_each_active_link_info(sta_adapter,
							      sta_link_info)
				wlan_hdd_set_powersave(sta_link_info, false, 0);
		}

		hdd_change_peer_state(adapter->deflink, (uint8_t *)reg_mac,
				      OL_TXRX_PEER_STATE_AUTH);
	}

	/* Only this experimental PAS start path is affected. Preserve the
	 * normal firmware command result and fail setup if it is rejected.
	 */
	if (passthru_ndi_fw_authorize) {
		status = sme_set_peer_authorized(adapter->mac_addr.bytes,
					 adapter->deflink->vdev_id);
		pr_err("OPAIRSHARENDIAUTH: vdev=%u status=%u\n",
		       adapter->deflink->vdev_id, status);
		if (QDF_IS_STATUS_ERROR(status)) {
			ret = qdf_status_to_os_return(status);
			goto delete_pe_session;
		}
	}

	/*
	 * Stop and restart of bus bw periodic work would happen
	 * as part of close adapter so no need to explicitly invoke
	 * ucfg_dp_bus_bw_compute_timer_try_stop API in cleanup.
	 */
	atomic_set(&opairshare_passthru_active_flag, 1);
	ucfg_dp_bus_bw_compute_timer_start(hdd_ctx->psoc);

	ret = opairshare_pas_mgmt_start(vdev, params->channel.freq);
	if (ret)
		goto delete_pe_session;
	mgmt_started = true;

	opairshare_trace_sta_hw(hdd_ctx, "before-monitor");
	ret = opairshare_aux_start(hdd_ctx, adapter, params->channel.freq);
	if (ret)
		goto delete_pe_session;
	aux_started = true;

	/* Real matcher reply before queues/dev are opened to App traffic. */
	ret = opairshare_pas_rx_auto_start(adapter->deflink->vdev_id,
			params->channel.freq, params->channel.bandwidth);
	if (ret)
		goto delete_pe_session;

	hdd_debug("Enabling queues");
	wlan_hdd_netif_queue_control(adapter,
				     WLAN_START_ALL_NETIF_QUEUE_N_CARRIER,
				     WLAN_CONTROL_PATH);

	if (!(adapter->dev->flags & IFF_UP))
		dev_open(adapter->dev, NULL);

	hdd_objmgr_put_vdev_by_user(vdev, WLAN_DP_ID);

	return 0;

delete_pe_session:
	/* Stop bridge before aux monitor so native_rx_worker drains cleanly. */
	if (mgmt_started)
		opairshare_pas_mgmt_stop(adapter->deflink->vdev_id);
	if (aux_started)
		opairshare_aux_stop(hdd_ctx);
	if (session_added)
		policy_mgr_decr_session_set_pcl(hdd_ctx->psoc,
						QDF_PASSTHRU_MODE,
						adapter->deflink->vdev_id);

	wlan_hdd_set_roaming_state(adapter->deflink, RSO_PASSTHRU_SET_CHANNEL,
				   true);

	sme_delete_pe_session(hdd_ctx->mac_handle,
			      adapter->deflink->vdev_id,
			      QDF_PASSTHRU_MODE);
	atomic_set(&opairshare_passthru_active_flag, 0);
	ucfg_dp_bus_bw_compute_timer_try_stop(hdd_ctx->psoc);
	ucfg_fwol_configure_global_params(hdd_ctx->psoc, hdd_ctx->pdev);
	wma_enable_disable_imps(hdd_ctx->pdev->pdev_objmgr.wlan_pdev_id, 1);
	sta_adapter = hdd_get_adapter(hdd_ctx, QDF_STA_MODE);
	if (sta_adapter) {
		hdd_adapter_for_each_active_link_info(sta_adapter,
						      sta_link_info)
			wlan_hdd_set_powersave(sta_link_info, true, 0);
	}

stop_adapter:
	wt_reset_diagnostic_monitor_rx();
	if (vdev)
		hdd_objmgr_put_vdev_by_user(vdev, WLAN_DP_ID);
	hdd_stop_no_trans(adapter->dev);

	return ret;
}

/**
 * wlan_hdd_wondertap_init() - Initialize wondertap interface
 * @handle: Pointer to store the wondertap handle
 * @params: Initialization parameters for wondertap interface
 *
 * This function initializes the wondertap interface with the provided
 * parameters. It allocates necessary resources and prepares the interface
 * for operation.
 *
 * Return: 0 on success, negative error code on failure
 */
static
int wlan_hdd_wondertap_init(void **handle,
			    const qdf_wondertap_init_params_t *params)
{
	struct hdd_context *hdd_ctx = cds_get_context(QDF_MODULE_ID_HDD);
	struct osif_vdev_sync *vdev_sync;
	struct hdd_adapter *adapter;
	struct hdd_wondertap_context *wt_ctx;
	uint8_t curr_cc[REG_ALPHA2_LEN + 1] = {0};
	QDF_STATUS status;
	int errno;

	hdd_enter();

	if (!hdd_ctx || !params || !handle)
		return -EINVAL;

	hdd_info("Self MAC:" QDF_MAC_ADDR_FMT " BSSID:" QDF_MAC_ADDR_FMT " freq:%d bandwidth:%d",
		 QDF_MAC_ADDR_REF(params->mac_addr),
		 QDF_MAC_ADDR_REF(params->bssid), params->channel.freq,
		 params->channel.bandwidth);

	hdd_info("Fixed Tx rate preamble:%d bw:%d gi:%d nss:%d mcs:%d",
		 params->tx_rate.preamble, params->tx_rate.bw,
		 params->tx_rate.gi, params->tx_rate.nss,
		 params->tx_rate.mcs);

	if (params->channel.bandwidth > WONDERTAP_RATE_BW_320 ||
	    params->tx_rate.bw > WONDERTAP_RATE_BW_320 ||
	    params->tx_rate.preamble > WONDERTAP_RATE_PREAMBLE_EHT ||
	    params->tx_rate.gi > WONDERTAP_RATE_GI_3_2_US ||
	    !params->tx_rate.nss)
		return -EINVAL;

	ASSERT_RTNL();

	errno = osif_vdev_sync_create_and_trans(hdd_ctx->parent_dev,
						&vdev_sync);
	if (errno)
		return errno;

	errno = wlan_hdd_validate_context(hdd_ctx);
	if (errno)
		goto destroy_sync;

	if (hdd_get_conparam() != QDF_GLOBAL_MISSION_MODE) {
		hdd_err("Command not allowed in mode:%d", hdd_get_conparam());
		errno = -EPERM;
		goto destroy_sync;
	}

	if (hdd_is_connection_in_progress(NULL, NULL)) {
		errno = -EBUSY;
		goto destroy_sync;
	}

	errno = hdd_trigger_psoc_idle_restart(hdd_ctx);
	if (errno) {
		hdd_err("Idle restart failed %d", errno);
		goto destroy_sync;
	}

	ucfg_reg_get_current_country(hdd_ctx->psoc, curr_cc);

	hdd_info("set regulatory cc:%s curr_cc:%s", params->country_code,
		 curr_cc);

	errno = hdd_reg_set_country(hdd_ctx, (char *)params->country_code);
	if (errno) {
		hdd_info("set country code failed:%d", errno);
		goto destroy_sync;
	}

	wt_ctx = qdf_mem_malloc(sizeof(*wt_ctx));
	if (!wt_ctx) {
		hdd_err("wondertap memory alloc failed");
		errno = -ENOMEM;
		goto mem_malloc_failed;
	}

	status = qdf_event_create(&wt_ctx->wondertap_vdev_event);
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("wondertap vdev up event creation failed");
		errno = qdf_status_to_os_return(status);
		goto create_wondertap_event_failed;
	}

	status = qdf_runtime_lock_init(&wt_ctx->wondertap_rtpm_lock);
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("passthrough mode rtpm lock creation failed");
		errno = qdf_status_to_os_return(status);
		goto create_rtpm_lock_failed;
	}

	status = qdf_wake_lock_create(&wt_ctx->wondertap_wakelock,
				      "wlan_passthrough");
	if (QDF_IS_STATUS_ERROR(status)) {
		hdd_err("passthrough mode wakelock creation failed");
		errno = qdf_status_to_os_return(status);
		goto create_wake_lock_failed;
	}

	qdf_wake_lock_acquire(&wt_ctx->wondertap_wakelock,
			      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);
	qdf_runtime_pm_prevent_suspend_sync(&wt_ctx->wondertap_rtpm_lock);

	g_wt_ctx = wt_ctx;

	adapter = __wlan_hdd_create_wondertap_intf(hdd_ctx, handle, params);
	if (IS_ERR_OR_NULL(adapter)) {
		errno = qdf_status_to_os_return(QDF_STATUS_E_FAILURE);
		goto create_wondertap_intf_failed;
	}

	wt_ctx->hdd_ctx = hdd_ctx;
	wt_ctx->wt_adapter = adapter;
	osif_vdev_sync_register(adapter->dev, vdev_sync);

	errno = __wlan_hdd_start_wondertap_intf(hdd_ctx, adapter, params);
	if (errno)
		goto start_wondertap_intf_failed;

	wt_ctx->hdd_ctx = hdd_ctx;
	wt_ctx->wt_adapter = adapter;
	wt_ctx->magic = get_random_u32();
	opairshare_wt_saved_params = *params;
	opairshare_wt_saved_params_valid = true;
	WRITE_ONCE(opairshare_wt_hot_suspended, false);

	*handle = (void *)wt_ctx->magic;

	osif_vdev_sync_trans_stop(vdev_sync);

	return errno;

start_wondertap_intf_failed:
	{
		int cleanup = opairshare_pas_rx_setup_abort(adapter->deflink->vdev_id);
		if (!cleanup)
			cleanup = opairshare_aux_stop(hdd_ctx);
		if (cleanup < 0) {
			hdd_err("RX auto setup cleanup failed %d; retain adapter/sync", cleanup);
			osif_vdev_sync_trans_stop(vdev_sync);
			return cleanup;
		}
	}
	osif_vdev_sync_unregister(adapter->dev);
	__wlan_hdd_destroy_wondertap_intf(hdd_ctx, adapter);

create_wondertap_intf_failed:
	qdf_runtime_pm_allow_suspend(&wt_ctx->wondertap_rtpm_lock);
	qdf_wake_lock_release(&wt_ctx->wondertap_wakelock,
			      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);
	qdf_wake_lock_destroy(&wt_ctx->wondertap_wakelock);

create_wake_lock_failed:
	qdf_runtime_lock_deinit(&wt_ctx->wondertap_rtpm_lock);

create_rtpm_lock_failed:
	qdf_event_destroy(&wt_ctx->wondertap_vdev_event);

create_wondertap_event_failed:
	qdf_mem_free(wt_ctx);

mem_malloc_failed:
	hdd_reg_set_country(hdd_ctx, curr_cc);

destroy_sync:
	osif_vdev_sync_trans_stop(vdev_sync);
	osif_vdev_sync_destroy(vdev_sync);
	g_wt_ctx = NULL;

	return errno;
}

/**
 * wlan_hdd_wondertap_deinit() - Deinitialize wondertap interface
 * @handle: Wondertap handle to deinitialize
 * @params: deinit parameters
 *
 * This function deinitializes the wondertap interface and releases all
 * resources allocated during initialization.
 *
 * Return: None
 */
static
void wlan_hdd_wondertap_deinit(void *handle,
			       const qdf_wondertap_deinit_params_t *params)
{
	struct hdd_context *hdd_ctx;
	struct hdd_adapter *wt_adapter;
	struct hdd_adapter *sta_adapter;
	struct wlan_hdd_link_info *sta_link_info;
	struct pkt_filter_cfg filter_req = {0};
	struct osif_vdev_sync *vdev_sync;
	int errno;
	u8 retired_id;
	bool rx_retire = false;

	hdd_enter();
	if (!g_wt_ctx || handle != (void *)g_wt_ctx->magic) {
		hdd_debug("Incorrect handle received - rejecting deinit");
		return;
	}

	ASSERT_RTNL();

	hdd_ctx = g_wt_ctx->hdd_ctx;
	wt_adapter = g_wt_ctx->wt_adapter;
	retired_id = wt_adapter->deflink->vdev_id;

	errno = osif_vdev_sync_trans_start_wait(wt_adapter->dev, &vdev_sync);
	if (errno)
		return;

	errno = wlan_hdd_validate_context(hdd_ctx);
	if (errno) {
		osif_vdev_sync_trans_stop(vdev_sync);
		return;
	}

	if (READ_ONCE(opairshare_wt_hot_suspended)) {
		WRITE_ONCE(opairshare_wt_hot_suspended, false);
		opairshare_wt_saved_params_valid = false;
		if (wt_adapter->dev->flags & IFF_UP)
			dev_close(wt_adapter->dev);
		osif_vdev_sync_unregister(wt_adapter->dev);
		osif_vdev_sync_wait_for_ops(vdev_sync);
		__wlan_hdd_destroy_wondertap_intf(hdd_ctx, wt_adapter);
		errno = hdd_reg_set_country(hdd_ctx, (char *)params->country_code);
		if (errno)
			hdd_info("set country code failed:%d", errno);
		qdf_wake_lock_destroy(&g_wt_ctx->wondertap_wakelock);
		qdf_runtime_lock_deinit(&g_wt_ctx->wondertap_rtpm_lock);
		qdf_event_destroy(&g_wt_ctx->wondertap_vdev_event);
		qdf_mem_free(g_wt_ctx);
		g_wt_ctx = NULL;
		osif_vdev_sync_trans_stop(vdev_sync);
		osif_vdev_sync_destroy(vdev_sync);
		hdd_exit();
		return;
	}

	if (g_wt_ctx->is_frame_filter_set) {
		filter_req.filter_action = HDD_RCV_FILTER_CLEAR;
		errno = wlan_hdd_set_filter(hdd_ctx, &filter_req,
					    wt_adapter->deflink->vdev_id);
		if (errno)
			hdd_debug("Clear frame type/subtype based filter failed:%d",
				  errno);
	}

	wlan_hdd_set_roaming_state(wt_adapter->deflink, RSO_PASSTHRU_SET_CHANNEL,
				   true);

	errno = __wlan_hdd_stop_wondertap_intf(hdd_ctx, wt_adapter, false);
	if (errno) {
		hdd_err("WonderTap stop failed %d; retaining adapter and sync", errno);
		sta_adapter = hdd_get_adapter(hdd_ctx, QDF_STA_MODE);
		if (sta_adapter) {
			hdd_adapter_for_each_active_link_info(sta_adapter,
							      sta_link_info)
				wlan_hdd_set_powersave(sta_link_info, true, 0);
		}
		osif_vdev_sync_trans_stop(vdev_sync);
		return;
	}

	osif_vdev_sync_unregister(wt_adapter->dev);
	osif_vdev_sync_wait_for_ops(vdev_sync);

	__wlan_hdd_destroy_wondertap_intf(hdd_ctx, wt_adapter);
	rx_retire = true;

	errno = hdd_reg_set_country(hdd_ctx, (char *)params->country_code);
	if (errno)
		hdd_info("set country code failed:%d", errno);

	sta_adapter = hdd_get_adapter(hdd_ctx, QDF_STA_MODE);
	if (sta_adapter) {
		hdd_adapter_for_each_active_link_info(sta_adapter,
						      sta_link_info)
			wlan_hdd_set_powersave(sta_link_info, true, 0);
	}

	qdf_runtime_pm_allow_suspend(&g_wt_ctx->wondertap_rtpm_lock);
	qdf_wake_lock_release(&g_wt_ctx->wondertap_wakelock,
			      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);
	qdf_wake_lock_destroy(&g_wt_ctx->wondertap_wakelock);
	qdf_runtime_lock_deinit(&g_wt_ctx->wondertap_rtpm_lock);
	qdf_event_destroy(&g_wt_ctx->wondertap_vdev_event);

	qdf_mem_free(g_wt_ctx);
	g_wt_ctx = NULL;
	opairshare_wt_saved_params_valid = false;
	WRITE_ONCE(opairshare_wt_hot_suspended, false);

	osif_vdev_sync_trans_stop(vdev_sync);
	osif_vdev_sync_destroy(vdev_sync);
	if (rx_retire)
		opairshare_pas_rx_session_retire(retired_id);
	hdd_exit();

	return;
}

/**
 * wlan_hdd_wondertap_set_freq() - Set operating frequency
 * @handle: Wondertap handle
 * @params: Channel parameters including frequency and bandwidth
 *
 * This function configures the operating frequency and bandwidth
 * for the wondertap interface based on the provided parameters.
 *
 * Return: 0 on success, negative error code on failure
 */
static
int wlan_hdd_wondertap_set_freq(void *handle,
				const qdf_wondertap_set_freq_params_t *params)
{
	struct hdd_context *hdd_ctx;
	struct hdd_adapter *wt_adapter;
	struct osif_vdev_sync *vdev_sync;
	QDF_STATUS status;
	int errno;

	hdd_info("set_freq:%d bandwidth:%d",
		 params->freq, params->bandwidth);

	if (!g_wt_ctx || handle != (void *)g_wt_ctx->magic) {
		hdd_debug("Incorrect handle received - rejecting set_freq");
		return -EINVAL;
	}

	hdd_ctx = g_wt_ctx->hdd_ctx;
	wt_adapter = g_wt_ctx->wt_adapter;

	errno = osif_vdev_sync_trans_start(wt_adapter->dev, &vdev_sync);
	if (errno)
		return errno;

	errno = wlan_hdd_validate_context(hdd_ctx);
	if (errno)
		goto stop_trans;

	if (READ_ONCE(opairshare_wt_hot_suspended)) {
		opairshare_wt_saved_params.channel = *params;
		WRITE_ONCE(opairshare_wt_req_bw, params->bandwidth);
		errno = 0;
		goto stop_trans;
	}

	/* The concurrency gate was written for a 20 MHz tap sharing a radio with
	 * a STA.  In the wide-channel profile the radio is exclusive and the
	 * whole point is a wider chandef, so the request goes through and SME is
	 * left to judge it; otherwise every bw != 0 is refused here, before the
	 * radio is asked anything.
	 */
	if (!READ_ONCE(passthru_chan_11ac) &&
	    !policy_mgr_is_chan_change_allowed_for_passthru(hdd_ctx->psoc,
							    wt_adapter->deflink->vdev_id,
							    params->freq,
							    wlan_hdd_wondertap_bw_to_hw_mode_bw(params->bandwidth))) {
		hdd_debug("Channel change not allowed freq:%d bw:%d",
			  params->freq, params->bandwidth);
		errno = -EINVAL;
		goto stop_trans;
	}

	status = __wlan_hdd_set_wondertap_channel(hdd_ctx, wt_adapter, params,
						  true);
	errno = qdf_status_to_os_return(status);
	if (!errno && opairshare_wt_saved_params_valid)
		opairshare_wt_saved_params.channel = *params;

stop_trans:
	osif_vdev_sync_trans_stop(vdev_sync);

	return errno;
}

/**
 * wlan_hdd_wondertap_set_filter() - Configure a specific hardware packet
 *  filter
 * @handle: Wondertap handle
 * @filter_type: type of filter to configure
 * @params: void pointer to filter-specific parameter structure.
 *
 * This function configures a specific hardware packet
 * for the wondertap interface based on the provided parameters.
 *
 * Return: 0 on success, negative error code on failure
 */
static
int wlan_hdd_wondertap_set_filter(void *handle,
				  qdf_wondertap_filter_type_t filter_type,
				  const void *params)
{
	struct hdd_context *hdd_ctx;
	struct hdd_adapter *wt_adapter;
	struct osif_vdev_sync *vdev_sync;
	struct pkt_filter_cfg filter_req = {0};
	qdf_wondertap_frame_filter_params_t *filter_params;
	QDF_STATUS status;
	int errno;

	if (!g_wt_ctx || handle != (void *)g_wt_ctx->magic) {
		hdd_debug("Incorrect handle received - rejecting set_filter");
		return -EINVAL;
	}

	if (READ_ONCE(opairshare_wt_hot_suspended))
		return -EBUSY;

	if (filter_type != QDF_WONDERTAP_FILTER_TYPE_FRAME) {
		hdd_debug("Invalid filter type:%d", filter_type);
		return -EINVAL;
	}

	/* validate the input params */
	filter_params = (qdf_wondertap_frame_filter_params_t *)params;
	if (!filter_params->enabled && !g_wt_ctx->is_frame_filter_set) {
		hdd_debug("No active filter to disable");
		return -EINVAL;
	}

	hdd_ctx = g_wt_ctx->hdd_ctx;
	wt_adapter = g_wt_ctx->wt_adapter;

	errno = osif_vdev_sync_op_start(wt_adapter->dev, &vdev_sync);
	if (errno)
		return errno;

	errno = wlan_hdd_validate_context(hdd_ctx);
	if (errno)
		goto stop_op;

	/* Support only one filter for now so override with latest one*/
	if (g_wt_ctx->is_frame_filter_set) {
		filter_req.filter_action = HDD_RCV_FILTER_CLEAR;
		status = wlan_hdd_set_filter(hdd_ctx, &filter_req,
					     wt_adapter->deflink->vdev_id);
		hdd_debug("clear frame type/subtype based filter status:%d",
			  status);
		if (!filter_params->enabled || status) {
			if (!status)
				g_wt_ctx->is_frame_filter_set = false;
			errno = qdf_status_to_os_return(status);
			goto stop_op;
		}
	}

	filter_req.filter_action = HDD_RCV_FILTER_SET;
	filter_req.num_params = 1;
	filter_req.params_data[0].protocol_layer = HDD_FILTER_PROTO_TYPE_MAC;
	filter_req.params_data[0].compare_flag = HDD_FILTER_CMP_TYPE_EQUAL;
	filter_req.params_data[0].data_length = 1;
	filter_req.params_data[0].data_offset = 0;
	filter_req.params_data[0].compare_data[0] =
		(filter_params->frame_type | filter_params->frame_subtype);
	filter_req.params_data[0].data_mask[0] = 0xFC;

	status = wlan_hdd_set_filter(hdd_ctx, &filter_req,
				    wt_adapter->deflink->vdev_id);
	if (status) {
		hdd_debug("Set frame type/subtype based filter failed:%d",
			  status);
		errno = qdf_status_to_os_return(status);
		goto stop_op;
	}

	g_wt_ctx->is_frame_filter_set = true;
	g_wt_ctx->frame_filter = filter_req.params_data[0].compare_data[0];

stop_op:
	osif_vdev_sync_op_stop(vdev_sync);

	return errno;
}

/**
 * wlan_hdd_wondertap_set_fixed_tx_rate() - Set fixed TX rate
 * @handle: Wondertap handle
 * @params: TX rate parameters including MCS, NSS, and preamble type
 *
 * This function configures a fixed transmission rate for the wondertap
 * interface. When set, all packets will be transmitted at the specified
 * rate instead of using rate adaptation.
 *
 * Return: 0 on success, negative error code on failure
 */
static int
wlan_hdd_wondertap_set_fixed_tx_rate(void *handle,
				const qdf_wondertap_tx_rate_params_t *params)
{
	struct hdd_context *hdd_ctx;
	struct hdd_adapter *wt_adapter;
	struct osif_vdev_sync *vdev_sync;
	int errno;

	hdd_info("fixed Tx rate preamble:%d bw:%d gi:%d nss:%d mcs:%d",
		 params->preamble, params->bw, params->gi,
		 params->nss, params->mcs);

	if (!g_wt_ctx || handle != (void *)g_wt_ctx->magic) {
		hdd_debug("Incorrect handle received - rejecting set_fixed_tx_rate");
		return -EINVAL;
	}

	if (params->bw > WONDERTAP_RATE_BW_320 ||
	    params->preamble > WONDERTAP_RATE_PREAMBLE_EHT ||
	    params->gi > WONDERTAP_RATE_GI_3_2_US ||
	    !params->nss)
		return -EINVAL;

	hdd_ctx = g_wt_ctx->hdd_ctx;
	wt_adapter = g_wt_ctx->wt_adapter;

	errno = osif_vdev_sync_trans_start(wt_adapter->dev, &vdev_sync);
	if (errno) {
		/* Cache the command?? */
		return errno;
	}

	errno = wlan_hdd_validate_context(hdd_ctx);
	if (errno)
		goto stop_trans;

	if (READ_ONCE(opairshare_wt_hot_suspended)) {
		opairshare_wt_saved_params.tx_rate = *params;
		errno = 0;
		goto stop_trans;
	}

	errno = __wlan_hdd_wondertap_set_fixed_tx_rate(wt_adapter, params);
	if (!errno && opairshare_wt_saved_params_valid)
		opairshare_wt_saved_params.tx_rate = *params;

stop_trans:
	osif_vdev_sync_trans_stop(vdev_sync);

	return errno;
}

/**
 * wlan_hdd_wondertap_set_tx_rate_mask() - Set TX rate mask
 * @handle: Wondertap handle
 * @params: TX rate mask parameters specifying allowed rates
 *
 * This function configures a mask of allowed transmission rates for the
 * wondertap interface. The rate adaptation algorithm will only select
 * rates that are enabled in the mask.
 *
 * Return: 0 on success, negative error code on failure
 */
static int
wlan_hdd_wondertap_set_tx_rate_mask(void *handle,
			const qdf_wondertap_tx_rate_mask_params_t *params)
{
	return -EPERM;
}

/**
 * wlan_hdd_wondertap_get_capabilities() - Populate supported capabilities
 * @handle: Wondertap handle
 * @features: Pointer to structure to store supported features
 *
 * This function populates the list of features that the
 * driver supports for the wondertap operation.
 *
 * Return: 0 on success, negative error code on failure
 */
static int
wlan_hdd_wondertap_get_capabilities(void *handle,
				    qdf_wondertap_capability_t *features)
{
	struct hdd_context *hdd_ctx = cds_get_context(QDF_MODULE_ID_HDD);
	int ret;

	if (!hdd_ctx)
		return -EBUSY;

	ret = wlan_hdd_validate_context(hdd_ctx);
	if (ret)
		return ret;

	qdf_mem_zero(features, sizeof(*features));

	features->bits.dynamic_freq = 1;
	features->bits.dynamic_fixed_tx_rate = 1;
	features->bits.frame_type_filter = 1;
	features->bits.custom_mgmt_retry_limit = 1;
	features->bits.custom_data_retry_limit = 1;
	features->bits.frame_type_filter = 1;
	if (policy_mgr_is_hw_dbs_capable(hdd_ctx->psoc))
		features->bits.sta_coexist = 1;

	return ret;
}

void hdd_sme_passthrough_mode_callback(uint8_t vdev_id, bool is_up)
{
	unsigned long flags;
	if (cds_is_driver_recovering())
		return;
	spin_lock_irqsave(&wt_event_lock, flags);
	if (wt_event_ctx && wt_event_ctx->vdev_id == vdev_id) {
		wt_event_ctx->vdev_is_up = is_up;
		qdf_event_set(&wt_event_ctx->wondertap_vdev_event);
	}
	spin_unlock_irqrestore(&wt_event_lock, flags);
}

/**
 * wlan_drv_wondertap_ops - Wondertap operations structure
 *
 * This structure defines the set of operations that the WLAN driver
 * provides to the wondertap framework. It includes callbacks for
 * initialization, configuration, and feature queries.
 */
static const qdf_wondertap_ops_t wlan_drv_wondertap_ops = {
	.init = wlan_hdd_wondertap_init,
	.deinit = wlan_hdd_wondertap_deinit,
	.set_freq = wlan_hdd_wondertap_set_freq,
	.set_filter = wlan_hdd_wondertap_set_filter,
	.set_fixed_tx_rate = wlan_hdd_wondertap_set_fixed_tx_rate,
	.set_tx_rate_mask = wlan_hdd_wondertap_set_tx_rate_mask,
	.get_capabilities = wlan_hdd_wondertap_get_capabilities,
};

/**
 * wlan_drv_wondertap_priv - Wondertap private data structure
 *
 * wondertap private data structure that holds the wonder
 * version supported and the operations table.
 */
static const qdf_wondertap_priv_t wlan_drv_wondertap_priv = {
	.ver = WONDER_VERSION_1_4_1,
	.wonder_ops = &wlan_drv_wondertap_ops,
};

/* Temporary hardware probe pins this module through an exported symbol. */
const struct wondertap_priv *opairshare_wondertap_test_priv(void)
{
	return &wlan_drv_wondertap_priv;
}
EXPORT_SYMBOL_GPL(opairshare_wondertap_test_priv);

int wlan_hdd_wondertap_register_ops(struct device *dev)
{
	int ret = pld_set_vendor_wonder_priv_data(dev, &wlan_drv_wondertap_priv);

	if (!ret)
		opairshare_aux_register_notifier();
	return ret;
}

void wlan_hdd_wondertap_unregister_ops(struct device *dev, bool force_cleanup)
{
	struct hdd_context *hdd_ctx;
	struct hdd_adapter *adapter;
	struct osif_vdev_sync *vdev_sync;
	QDF_STATUS status;

	hdd_enter();
	pld_set_vendor_wonder_priv_data(dev, NULL);
	hdd_debug("g_wt_ctx_valid %d force %d",
		  g_wt_ctx ? 1 : 0, force_cleanup);

	hdd_hold_rtnl_lock();

	if (force_cleanup && g_wt_ctx) {
		bool was_hot_suspended = READ_ONCE(opairshare_wt_hot_suspended);

		WRITE_ONCE(opairshare_wt_hot_suspended, false);
		opairshare_wt_saved_params_valid = false;
		hdd_ctx = g_wt_ctx->hdd_ctx;
		adapter = g_wt_ctx->wt_adapter;

		if (!was_hot_suspended) {
			/* Drop the aux route first: it holds a dev_hold() on this netdev
			 * and would otherwise keep unregister_netdevice() waiting for a
			 * reference that nothing else can release.  This path never runs
			 * __wlan_hdd_stop_wondertap_intf(), so it has to do it here.
			 */
			opairshare_pas_aux_pre_stop(adapter);
			opairshare_aux_abandon_state();

			/* Same reason, different owner.  The flow-control bind takes a
			 * dev_hold() that only opairshare_flow_forget_locked() returns,
			 * and that function refuses while the bridge still looks
			 * accepting or while frames are pending -- both of which are
			 * permanent once the MAC has crashed.  Refusing there leaves
			 * Usage count = 2 and unregister_netdevice() below never
			 * returns, with RTNL held.  Nothing in that path can be
			 * retried, so use the abandoning variant.
			 */
			opairshare_pas_mgmt_abandon(adapter->deflink->vdev_id);

			wlan_hdd_netif_queue_control(adapter,
					     WLAN_STOP_ALL_NETIF_QUEUE_N_CARRIER,
					     WLAN_CONTROL_PATH);

			dev_close(adapter->dev);

			qdf_event_reset(&g_wt_ctx->wondertap_vdev_event);
			sme_delete_pe_session(hdd_ctx->mac_handle, adapter->deflink->vdev_id,
					      QDF_PASSTHRU_MODE);

			status = qdf_wait_for_event_completion(&g_wt_ctx->wondertap_vdev_event,
							       WLAN_WONDERTAP_VDEV_OP_TIMEOUT_MS);
			if (QDF_IS_STATUS_ERROR(status))
				hdd_err("wondertap vdev teardown failed:%d", status);

			policy_mgr_decr_session_set_pcl(hdd_ctx->psoc, QDF_PASSTHRU_MODE,
							adapter->deflink->vdev_id);

			hdd_stop_adapter(hdd_ctx, adapter);
			hdd_deinit_adapter(hdd_ctx, adapter, true);
		}

		if (was_hot_suspended && (adapter->dev->flags & IFF_UP))
			dev_close(adapter->dev);
		vdev_sync = osif_vdev_sync_unregister(adapter->dev);
		osif_vdev_sync_destroy(vdev_sync);

		__wlan_hdd_destroy_wondertap_intf(hdd_ctx, adapter);

		if (!was_hot_suspended) {
			qdf_runtime_pm_allow_suspend(&g_wt_ctx->wondertap_rtpm_lock);
			qdf_wake_lock_release(&g_wt_ctx->wondertap_wakelock,
					      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);
		}
		qdf_wake_lock_destroy(&g_wt_ctx->wondertap_wakelock);
		qdf_runtime_lock_deinit(&g_wt_ctx->wondertap_rtpm_lock);
		qdf_event_destroy(&g_wt_ctx->wondertap_vdev_event);
		qdf_mem_free(g_wt_ctx);
		g_wt_ctx = NULL;
	}

	hdd_release_rtnl_lock();
	opairshare_aux_unregister_notifier();
	hdd_exit();
}

/*
 * Fast kernel-level hot-suspend / hot-resume for AWDL passthrough mode.
 *
 * Suspend (write 1): stops PAS mgmt bridge + aux RX monitor (releasing
 * monitor_mode_wakelock and restoring regular RXDMA), tears down the firmware
 * PAS vdev, restores IMPS and STA BMPS powersave, releases wlan_passthrough +
 * PCIe runtime PM locks, and retires the RX MAC filter session -- while keeping
 * the wondertap0 netdev, vdev_sync, and wonder0 IBSS intact.
 *
 * Resume (write 0): re-acquires the power locks, runs psoc idle restart if
 * needed, and brings the PAS vdev + aux RX monitor + wondertap0 queues back up
 * from cached init parameters without recreating netdevs or invoking shell/iw.
 */
static int opairshare_hot_suspend_set(const char *value,
				      const struct kernel_param *kp)
{
	struct hdd_context *hdd_ctx;
	struct hdd_adapter *wt_adapter;
	struct hdd_adapter *sta_adapter;
	struct wlan_hdd_link_info *sta_link_info;
	struct pkt_filter_cfg filter_req = {0};
	struct osif_vdev_sync *vdev_sync;
	bool want;
	u8 retired_id;
	int errno;

	errno = kstrtobool(value, &want);
	if (errno)
		return errno;

	hdd_hold_rtnl_lock();

	if (!g_wt_ctx || !g_wt_ctx->wt_adapter) {
		hdd_release_rtnl_lock();
		return -ENODEV;
	}

	hdd_ctx = g_wt_ctx->hdd_ctx;
	wt_adapter = g_wt_ctx->wt_adapter;

	if (want) {
		if (READ_ONCE(opairshare_wt_hot_suspended)) {
			hdd_release_rtnl_lock();
			return 0;
		}
		retired_id = wt_adapter->deflink->vdev_id;

		errno = osif_vdev_sync_trans_start_wait(wt_adapter->dev,
							&vdev_sync);
		if (errno) {
			hdd_release_rtnl_lock();
			return errno;
		}

		errno = wlan_hdd_validate_context(hdd_ctx);
		if (errno) {
			osif_vdev_sync_trans_stop(vdev_sync);
			hdd_release_rtnl_lock();
			return errno;
		}

		if (g_wt_ctx->is_frame_filter_set) {
			filter_req.filter_action = HDD_RCV_FILTER_CLEAR;
			wlan_hdd_set_filter(hdd_ctx, &filter_req,
					    wt_adapter->deflink->vdev_id);
			g_wt_ctx->is_frame_filter_set = false;
		}

		wlan_hdd_set_roaming_state(wt_adapter->deflink,
					   RSO_PASSTHRU_SET_CHANNEL, true);

		errno = __wlan_hdd_stop_wondertap_intf(hdd_ctx, wt_adapter, true);
		if (errno) {
			hdd_err("OPAIRSHAREHOTSUSPEND: stop failed %d", errno);
			osif_vdev_sync_trans_stop(vdev_sync);
			hdd_release_rtnl_lock();
			return errno;
		}

		sta_adapter = hdd_get_adapter(hdd_ctx, QDF_STA_MODE);
		if (sta_adapter) {
			hdd_adapter_for_each_active_link_info(sta_adapter,
							      sta_link_info)
				wlan_hdd_set_powersave(sta_link_info, true, 0);
		}

		qdf_runtime_pm_allow_suspend(&g_wt_ctx->wondertap_rtpm_lock);
		qdf_wake_lock_release(&g_wt_ctx->wondertap_wakelock,
				      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);

		WRITE_ONCE(opairshare_wt_hot_suspended, true);
		osif_vdev_sync_trans_stop(vdev_sync);
		opairshare_pas_rx_session_retire(retired_id);

		pr_info("OPAIRSHAREHOTSUSPEND: suspended vdev=%u (wakelocks released)\n",
			retired_id);
		hdd_release_rtnl_lock();
		return 0;
	}

	/* Resume path (want == false) */
	if (!READ_ONCE(opairshare_wt_hot_suspended)) {
		hdd_release_rtnl_lock();
		return 0;
	}
	if (!opairshare_wt_saved_params_valid) {
		hdd_release_rtnl_lock();
		return -EINVAL;
	}

	errno = osif_vdev_sync_trans_start_wait(wt_adapter->dev, &vdev_sync);
	if (errno) {
		hdd_release_rtnl_lock();
		return errno;
	}

	errno = wlan_hdd_validate_context(hdd_ctx);
	if (errno) {
		osif_vdev_sync_trans_stop(vdev_sync);
		hdd_release_rtnl_lock();
		return errno;
	}

	if (hdd_is_connection_in_progress(NULL, NULL)) {
		osif_vdev_sync_trans_stop(vdev_sync);
		hdd_release_rtnl_lock();
		return -EBUSY;
	}

	errno = hdd_trigger_psoc_idle_restart(hdd_ctx);
	if (errno) {
		hdd_err("OPAIRSHAREHOTSUSPEND: idle restart failed %d", errno);
		osif_vdev_sync_trans_stop(vdev_sync);
		hdd_release_rtnl_lock();
		return errno;
	}

	qdf_wake_lock_acquire(&g_wt_ctx->wondertap_wakelock,
			      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);
	qdf_runtime_pm_prevent_suspend_sync(&g_wt_ctx->wondertap_rtpm_lock);

	errno = __wlan_hdd_start_wondertap_intf(hdd_ctx, wt_adapter,
						&opairshare_wt_saved_params);
	if (errno) {
		int cleanup = opairshare_pas_rx_setup_abort(
			wt_adapter->deflink->vdev_id);

		if (!cleanup)
			cleanup = opairshare_aux_stop(hdd_ctx);
		qdf_runtime_pm_allow_suspend(&g_wt_ctx->wondertap_rtpm_lock);
		qdf_wake_lock_release(&g_wt_ctx->wondertap_wakelock,
				      WIFI_POWER_EVENT_WAKELOCK_PASSTHRU);
		hdd_err("OPAIRSHAREHOTSUSPEND: resume failed %d cleanup=%d",
			errno, cleanup);
		osif_vdev_sync_trans_stop(vdev_sync);
		hdd_release_rtnl_lock();
		return errno;
	}

	WRITE_ONCE(opairshare_wt_hot_suspended, false);
	osif_vdev_sync_trans_stop(vdev_sync);

	pr_info("OPAIRSHAREHOTSUSPEND: resumed vdev=%u freq=%u bw=%u\n",
		wt_adapter->deflink->vdev_id,
		opairshare_wt_saved_params.channel.freq,
		opairshare_wt_saved_params.channel.bandwidth);
	hdd_release_rtnl_lock();
	return 0;
}

static int opairshare_hot_suspend_get(char *buf, const struct kernel_param *kp)
{
	return scnprintf(buf, 8, "%u\n",
			 READ_ONCE(opairshare_wt_hot_suspended) ? 1 : 0);
}

static const struct kernel_param_ops opairshare_hot_suspend_ops = {
	.set = opairshare_hot_suspend_set,
	.get = opairshare_hot_suspend_get,
};
module_param_cb(passthru_hot_suspend, &opairshare_hot_suspend_ops, NULL, 0644);
MODULE_PARM_DESC(passthru_hot_suspend,
		 "Fast AWDL hot-suspend: 1=release wakelocks & stop PAS/aux vdevs keeping netdev, 0=resume");
