/* SPDX-License-Identifier: GPL-2.0-only */
/* Included only by wma_data.c, after the native wma_tx_packet definition. */
#ifdef DRIVER_PASSTHRU_MODE
/* Defined in wlan_hdd_wondertap.c and already consumed by the vdev-start hook
 * in target_if_vdev_mgr_tx_ops.c, which turns it into
 * WMI_HOST_MODE_11AC_VHT80.  The TX path has to agree with that decision:
 * a tx_param that asks for 20 MHz makes the wide bring-up useless.
 */
extern bool opairshare_passthru_want_wide(void);
extern bool opairshare_passthru_is_active(void);
#include <linux/workqueue.h>
#include <linux/hrtimer.h>
#include <linux/wait.h>
#include <linux/slab.h>
#include <linux/module.h>
#include <linux/moduleparam.h>
#include <linux/ieee80211.h>
#include "wlan_cm_roam_api.h"

static bool passthru_mgmt_bridge;
module_param(passthru_mgmt_bridge, bool, 0644);
MODULE_PARM_DESC(passthru_mgmt_bridge, "Opt-in PAS/NDI netdev management TX via native WMI");

static bool passthru_mgmt_home_channel;
module_param(passthru_mgmt_home_channel, bool, 0644);
MODULE_PARM_DESC(passthru_mgmt_home_channel, "PAS-only diagnostic current-channel management TX");
static bool passthru_mgmt_raw_tx;
module_param(passthru_mgmt_raw_tx, bool, 0644);
MODULE_PARM_DESC(passthru_mgmt_raw_tx, "PAS-only diagnostic WMI RAW non-pause TID at native 6Mbps");

static bool passthru_awdl_wmi_raw;
module_param(passthru_awdl_wmi_raw, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_wmi_raw,
                "Diagnostic: PAS AWDL QoS data over native WMI RAW TX");

/* MWS/WCI-2 & MCC coexistence controls:
 *   passthru_coex_modem_mode:
 *     0 = disabled (legacy)
 *     1 = WMI_MODEM_POWER_STATE_CMDID(OFF/ON)
 *     2 = mode 1 + WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM(0/1)
 *     3 = mode 2 + WMI_COEX_SET_TRAFFIC_SHAPING_MODE(0/1) + WMI_CHAN_AVOID_RPT_ALLOW(0/1)
 *     4 = mode 3 + MWSCOEX_PCC/SCC_CHAVD_DELAY + MWSCOEX_SET_5GNR_PWR_LIMIT (when >0)
 */
static unsigned int passthru_coex_modem_mode = 2;
module_param(passthru_coex_modem_mode, uint, 0644);
MODULE_PARM_DESC(passthru_coex_modem_mode,
		 "AWDL active-transfer MWS suppression: 0=off, 1=WCI-2, 2=+no-4G-FTDM, 3=+no-shaping+no-ca, 4=+5GNR-pwr/delay");

static unsigned int passthru_coex_5gnr_pwr_limit;
module_param(passthru_coex_5gnr_pwr_limit, uint, 0644);
MODULE_PARM_DESC(passthru_coex_5gnr_pwr_limit,
		 "Mode>=4 MWSCOEX 5G-NR power limit in dBm (0=default/off, 3..21=dBm)");

static unsigned int passthru_coex_chavd_delay;
module_param(passthru_coex_chavd_delay, uint, 0644);
MODULE_PARM_DESC(passthru_coex_chavd_delay,
		 "Mode>=4 MWSCOEX PCC/SCC chavd delay in seconds (0=default/off, 1..600)");

static bool passthru_coex_disable_mcc_tdm;
module_param(passthru_coex_disable_mcc_tdm, bool, 0644);
MODULE_PARM_DESC(passthru_coex_disable_mcc_tdm,
		 "Mode>=3 also send WMI_COEX_CONFIG_COEX_ENABLE_MCC_TDM=0 during active transfer");

static bool passthru_sta_149_wide;
module_param(passthru_sta_149_wide, bool, 0644);
MODULE_PARM_DESC(passthru_sta_149_wide,
		 "Opt-in: promote 5745MHz narrow STA vdev start container to 80MHz superset for SCC with 80MHz AWDL");

bool opairshare_passthru_sta_149_wide(void)
{
	return READ_ONCE(passthru_sta_149_wide);
}

static unsigned int passthru_mcc_quota = 80;
static unsigned int passthru_mcc_idle_quota;
static unsigned int passthru_mcc_latency = 100;
static bool passthru_mcc_rtscts = true;
module_param(passthru_mcc_rtscts, bool, 0644);
MODULE_PARM_DESC(passthru_mcc_rtscts,
		 "Enable WMI_VDEV_PARAM_MCC_RTSCTS_PROTECTION_ENABLE on PAS vdev when MCC quota is applied");

static bool passthru_coex_pause_rso = true;
module_param(passthru_coex_pause_rso, bool, 0644);
MODULE_PARM_DESC(passthru_coex_pause_rso,
		 "Pause STA firmware roam scan offload (RSO) during active AWDL transfer");

static bool passthru_coex_modem_active;
static atomic_t opairshare_coex_modem_suppressed = ATOMIC_INIT(0);
static atomic_t opairshare_coex_rso_paused = ATOMIC_INIT(0);
static uint8_t opairshare_coex_rso_vdev = WLAN_INVALID_VDEV_ID;
static atomic_t opairshare_mcc_quota_applied = ATOMIC_INIT(0);
static uint8_t opairshare_mcc_rtscts_vdev = WLAN_INVALID_VDEV_ID;
static uint32_t opairshare_mcc_lat_freq;
static bool opairshare_mcc_mas_saved;
static bool opairshare_mcc_mas_prev = true;

struct opairshare_coex_snap {
	unsigned int mode;
	bool disable_mcc_tdm;
	unsigned int chavd_delay;
	unsigned int pwr_limit;
	uint8_t vdev_id;
};
static struct opairshare_coex_snap opairshare_coex_saved;

bool opairshare_coex_transfer_active(void)
{
	return READ_ONCE(passthru_coex_modem_active);
}

static void opairshare_find_active_vdevs(tp_wma_handle wma,
					 uint8_t *pas_vdev, uint32_t *pas_freq,
					 uint8_t *sta_vdev, uint32_t *sta_freq)
{
	uint32_t i;
	uint8_t fallback_sta = WLAN_INVALID_VDEV_ID;
	uint32_t fallback_freq = 0;

	*pas_vdev = WLAN_INVALID_VDEV_ID;
	*pas_freq = 0;
	*sta_vdev = WLAN_INVALID_VDEV_ID;
	*sta_freq = 0;
	if (!wma || !wma->interfaces)
		return;
	for (i = 0; i < wma->max_bssid; i++) {
		struct wlan_objmgr_vdev *vdev = wma->interfaces[i].vdev;
		uint32_t freq;

		if (!vdev)
			continue;
		if (wlan_vdev_mlme_get_opmode(vdev) == QDF_PASSTHRU_MODE) {
			freq = wma->interfaces[i].ch_freq;
			*pas_vdev = (uint8_t)i;
			*pas_freq = freq ? freq : 5745;
			break;
		}
	}
	for (i = 0; i < wma->max_bssid; i++) {
		struct wlan_objmgr_vdev *vdev = wma->interfaces[i].vdev;
		uint32_t freq;

		if (!vdev)
			continue;
		if (wlan_vdev_mlme_get_opmode(vdev) != QDF_STA_MODE)
			continue;
		freq = wma->interfaces[i].ch_freq;
		if (!freq)
			continue;
		if (fallback_sta == WLAN_INVALID_VDEV_ID) {
			fallback_sta = (uint8_t)i;
			fallback_freq = freq;
		}
		/* Prefer a high-band non-same-channel STA that actually shares
		 * the radio MAC with PAS (i.e. MCC, not SBS).
		 */
		if (*pas_freq >= 5180 && freq >= 5180 && freq != *pas_freq &&
		    (!wma->psoc || !policy_mgr_are_sbs_chan(wma->psoc, *pas_freq, freq))) {
			*sta_vdev = (uint8_t)i;
			*sta_freq = freq;
			return;
		}
	}
	if (fallback_sta != WLAN_INVALID_VDEV_ID) {
		*sta_vdev = fallback_sta;
		*sta_freq = fallback_freq;
	}
}

static int opairshare_mcc_quota_apply(unsigned int quota)
{
	tp_wma_handle wma = cds_get_context(QDF_MODULE_ID_WMA);
	uint8_t pas_vdev, sta_vdev, prev_rts_vdev;
	uint32_t pas_freq, sta_freq;
	unsigned int lat;
	bool mas_prev = true;
	QDF_STATUS s_sched, s_quota, s_lat = QDF_STATUS_SUCCESS, s_rts = QDF_STATUS_SUCCESS;

	if (!wma || !wma->wmi_handle)
		return -ENODEV;
	if (quota < 20 || quota > 80)
		return -EINVAL;

	opairshare_find_active_vdevs(wma, &pas_vdev, &pas_freq,
				     &sta_vdev, &sta_freq);
	if (pas_vdev == WLAN_INVALID_VDEV_ID || sta_vdev == WLAN_INVALID_VDEV_ID ||
	    pas_freq < 5180 || sta_freq < 5180 || pas_freq == sta_freq ||
	    (wma->psoc && policy_mgr_are_sbs_chan(wma->psoc, pas_freq, sta_freq))) {
		pr_info("OPAIRSHAREMCC: SKIP pas_vdev=%u(%u) sta_vdev=%u(%u) quota=%u\n",
			pas_vdev, pas_freq, sta_vdev, sta_freq, quota);
		return 0;
	}

	if (wma->psoc) {
		if (!opairshare_mcc_mas_saved) {
			if (QDF_IS_STATUS_SUCCESS(
			    policy_mgr_get_dynamic_mcc_adaptive_sch(wma->psoc, &mas_prev)))
				opairshare_mcc_mas_prev = mas_prev;
			else
				opairshare_mcc_mas_prev = true;
			opairshare_mcc_mas_saved = true;
		}
		policy_mgr_set_dynamic_mcc_adaptive_sch(wma->psoc, false);
	}
	s_sched = wma_set_enable_disable_mcc_adaptive_scheduler(0);
	s_quota = wmi_unified_set_mcc_channel_time_quota_cmd(wma->wmi_handle,
							     pas_freq, quota,
							     sta_freq);
	lat = READ_ONCE(passthru_mcc_latency);
	if (lat >= 30 && lat <= 200) {
		s_lat = wmi_unified_set_mcc_channel_time_latency_cmd(wma->wmi_handle,
								     pas_freq, lat);
		WRITE_ONCE(opairshare_mcc_lat_freq, pas_freq);
	} else if (READ_ONCE(opairshare_mcc_lat_freq)) {
		s_lat = wmi_unified_set_mcc_channel_time_latency_cmd(wma->wmi_handle,
								     READ_ONCE(opairshare_mcc_lat_freq),
								     0);
		WRITE_ONCE(opairshare_mcc_lat_freq, 0);
	}
	prev_rts_vdev = READ_ONCE(opairshare_mcc_rtscts_vdev);
	if (READ_ONCE(passthru_mcc_rtscts)) {
		s_rts = wma_vdev_set_param(wma->wmi_handle, pas_vdev,
					   WMI_VDEV_PARAM_MCC_RTSCTS_PROTECTION_ENABLE,
					   1);
		WRITE_ONCE(opairshare_mcc_rtscts_vdev, pas_vdev);
	} else if (prev_rts_vdev != WLAN_INVALID_VDEV_ID) {
		WRITE_ONCE(opairshare_mcc_rtscts_vdev, WLAN_INVALID_VDEV_ID);
		if (wma->interfaces && prev_rts_vdev < wma->max_bssid &&
		    wma->interfaces[prev_rts_vdev].vdev)
			s_rts = wma_vdev_set_param(wma->wmi_handle, prev_rts_vdev,
						   WMI_VDEV_PARAM_MCC_RTSCTS_PROTECTION_ENABLE,
						   0);
	}
	atomic_set(&opairshare_mcc_quota_applied, 1);
	pr_info("OPAIRSHAREMCC: APPLY pas=%u(vdev=%u) sta=%u(vdev=%u) quota=%u/%u lat=%u sched_rc=%d quota_rc=%d lat_rc=%d rts_rc=%d\n",
		pas_freq, pas_vdev, sta_freq, sta_vdev, quota, 100 - quota, lat,
		s_sched, s_quota, s_lat, s_rts);
	return QDF_IS_STATUS_ERROR(s_quota) ? -EIO : 0;
}

static void opairshare_mcc_quota_restore(void)
{
	tp_wma_handle wma;
	QDF_STATUS s_sched, s_lat = QDF_STATUS_SUCCESS, s_rts = QDF_STATUS_SUCCESS;
	uint8_t rts_vdev;
	uint32_t lat_freq;
	bool mas_en;

	if (atomic_xchg(&opairshare_mcc_quota_applied, 0) != 1)
		return;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->wmi_handle) {
		WRITE_ONCE(opairshare_mcc_rtscts_vdev, WLAN_INVALID_VDEV_ID);
		WRITE_ONCE(opairshare_mcc_lat_freq, 0);
		opairshare_mcc_mas_saved = false;
		return;
	}
	rts_vdev = READ_ONCE(opairshare_mcc_rtscts_vdev);
	if (rts_vdev != WLAN_INVALID_VDEV_ID) {
		WRITE_ONCE(opairshare_mcc_rtscts_vdev, WLAN_INVALID_VDEV_ID);
		if (wma->interfaces && rts_vdev < wma->max_bssid &&
		    wma->interfaces[rts_vdev].vdev)
			s_rts = wma_vdev_set_param(wma->wmi_handle, rts_vdev,
						   WMI_VDEV_PARAM_MCC_RTSCTS_PROTECTION_ENABLE,
						   0);
	}
	lat_freq = READ_ONCE(opairshare_mcc_lat_freq);
	if (lat_freq) {
		WRITE_ONCE(opairshare_mcc_lat_freq, 0);
		s_lat = wmi_unified_set_mcc_channel_time_latency_cmd(wma->wmi_handle,
								     lat_freq, 0);
	}
	mas_en = opairshare_mcc_mas_saved ? opairshare_mcc_mas_prev : true;
	opairshare_mcc_mas_saved = false;
	if (wma->psoc)
		policy_mgr_set_dynamic_mcc_adaptive_sch(wma->psoc, mas_en);
	s_sched = wma_set_enable_disable_mcc_adaptive_scheduler(mas_en ? 1 : 0);
	pr_info("OPAIRSHAREMCC: RESTORE mas=%u sched_rc=%d lat_rc=%d rts_rc=%d\n",
		mas_en, s_sched, s_lat, s_rts);
}

static int opairshare_mcc_quota_set(const char *value,
				    const struct kernel_param *kp)
{
	unsigned int val;
	int rc = kstrtouint(value, 0, &val);

	if (rc)
		return rc;
	if (val != 0 && (val < 20 || val > 80))
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, val);
	if (val == 0) {
		opairshare_mcc_quota_restore();
	} else if (READ_ONCE(passthru_coex_modem_active)) {
		/* Apply immediately only when a transfer is currently active;
		 * otherwise keep idle STA adaptive until transfer begins.
		 */
		opairshare_mcc_quota_apply(val);
	}
	return 0;
}

static const struct kernel_param_ops opairshare_mcc_quota_ops = {
	.set = opairshare_mcc_quota_set,
	.get = param_get_uint,
};
module_param_cb(passthru_mcc_quota, &opairshare_mcc_quota_ops,
		&passthru_mcc_quota, 0644);
MODULE_PARM_DESC(passthru_mcc_quota,
		 "5G MCC channel time quota for AWDL (0=adaptive/off, 20..80=fixed % during transfer)");

static int opairshare_mcc_idle_quota_set(const char *value,
					 const struct kernel_param *kp)
{
	unsigned int val;
	int rc = kstrtouint(value, 0, &val);

	if (rc)
		return rc;
	if (val != 0 && (val < 20 || val > 50))
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, val);
	if (!READ_ONCE(passthru_coex_modem_active)) {
		if (val >= 20 && opairshare_passthru_is_active())
			opairshare_mcc_quota_apply(val);
		else if (val == 0)
			opairshare_mcc_quota_restore();
	}
	return 0;
}

static const struct kernel_param_ops opairshare_mcc_idle_quota_ops = {
	.set = opairshare_mcc_idle_quota_set,
	.get = param_get_uint,
};
module_param_cb(passthru_mcc_idle_quota, &opairshare_mcc_idle_quota_ops,
		&passthru_mcc_idle_quota, 0644);
MODULE_PARM_DESC(passthru_mcc_idle_quota,
		 "5G MCC discovery-phase sparse quota for AWDL (0=off, 20..50=fixed % while awake & idle)");

static int opairshare_mcc_latency_set(const char *value,
				      const struct kernel_param *kp)
{
	unsigned int val;
	int rc = kstrtouint(value, 0, &val);

	if (rc)
		return rc;
	if (val != 0 && (val < 30 || val > 200))
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, val);
	if (READ_ONCE(passthru_coex_modem_active) &&
	    atomic_read(&opairshare_mcc_quota_applied) == 1) {
		unsigned int q = READ_ONCE(passthru_mcc_quota);

		if (q >= 20 && q <= 80)
			opairshare_mcc_quota_apply(q);
	}
	return 0;
}

static const struct kernel_param_ops opairshare_mcc_latency_ops = {
	.set = opairshare_mcc_latency_set,
	.get = param_get_uint,
};
module_param_cb(passthru_mcc_latency, &opairshare_mcc_latency_ops,
		&passthru_mcc_latency, 0644);
MODULE_PARM_DESC(passthru_mcc_latency,
		 "5G MCC channel time latency for AWDL in ms (0=FW default, 30..200=dwell cycle; default 100)");

static int opairshare_coex_mws_query_set(const char *value,
					 const struct kernel_param *kp)
{
	tp_wma_handle wma = cds_get_context(QDF_MODULE_ID_WMA);
	unsigned int req;
	uint8_t pas_vdev, sta_vdev, vdev_id;
	uint32_t pas_freq, sta_freq;
	QDF_STATUS s1, s2, s3, s4, s5;
	int rc = kstrtouint(value, 0, &req);

	if (rc)
		return rc;
	if (!req)
		return 0;
	if (!wma || !wma->wmi_handle)
		return -ENODEV;

	opairshare_find_active_vdevs(wma, &pas_vdev, &pas_freq,
				     &sta_vdev, &sta_freq);
	if (req == 2 && sta_vdev != WLAN_INVALID_VDEV_ID)
		vdev_id = sta_vdev;
	else if (pas_vdev != WLAN_INVALID_VDEV_ID)
		vdev_id = pas_vdev;
	else if (sta_vdev != WLAN_INVALID_VDEV_ID)
		vdev_id = sta_vdev;
	else
		vdev_id = 0;

	s1 = wmi_unified_send_mws_coex_req_cmd(wma->wmi_handle, vdev_id,
					       WMI_MWS_COEX_STATE);
	s2 = wmi_unified_send_mws_coex_req_cmd(wma->wmi_handle, vdev_id,
					       WMI_MWS_COEX_DPWB_STATE);
	s3 = wmi_unified_send_mws_coex_req_cmd(wma->wmi_handle, vdev_id,
					       WMI_MWS_COEX_TDM_STATE);
	s4 = wmi_unified_send_mws_coex_req_cmd(wma->wmi_handle, vdev_id,
					       WMI_MWS_COEX_IDRX_STATE);
	s5 = wmi_unified_send_mws_coex_req_cmd(wma->wmi_handle, vdev_id,
					       WMI_MWS_COEX_ANTENNA_SHARING_STATE);
	pr_info("OPAIRSHAREMWS: QUERY req=%u vdev=%u pas=%u(%u) sta=%u(%u) rc=%d,%d,%d,%d,%d\n",
		req, vdev_id, pas_vdev, pas_freq, sta_vdev, sta_freq,
		s1, s2, s3, s4, s5);
	return 0;
}

static int opairshare_coex_mws_query_get(char *buf, const struct kernel_param *kp)
{
	return scnprintf(buf, 8, "0\n");
}

static const struct kernel_param_ops opairshare_coex_mws_query_ops = {
	.set = opairshare_coex_mws_query_set,
	.get = opairshare_coex_mws_query_get,
};
module_param_cb(passthru_coex_mws_query, &opairshare_coex_mws_query_ops,
		NULL, 0644);
MODULE_PARM_DESC(passthru_coex_mws_query,
		 "Write 1 (PAS vdev) or 2 (STA vdev) to dump all 5 FW MWS coex states to dmesg");

static int opairshare_send_modem_power_state(uint32_t state,
					     const struct opairshare_coex_snap *snap)
{
	tp_wma_handle wma = cds_get_context(QDF_MODULE_ID_WMA);
	wmi_modem_power_state_cmd_param *cmd;
	wmi_buf_t buf;
	uint16_t len = sizeof(*cmd);
	bool off = (state == WMI_MODEM_STATE_OFF);
	unsigned int mode = snap ? snap->mode : 0;
	QDF_STATUS status;
	QDF_STATUS s_ftdm = QDF_STATUS_SUCCESS;
	QDF_STATUS s_shape = QDF_STATUS_SUCCESS;
	QDF_STATUS s_ca = QDF_STATUS_SUCCESS;
	QDF_STATUS s_mcctdm = QDF_STATUS_SUCCESS;
	QDF_STATUS s_pcc = QDF_STATUS_SUCCESS;
	QDF_STATUS s_scc = QDF_STATUS_SUCCESS;
	QDF_STATUS s_pwr = QDF_STATUS_SUCCESS;

	if (!wma || !wma->wmi_handle)
		return -ENODEV;

	buf = wmi_buf_alloc(wma->wmi_handle, len);
	if (!buf)
		return -ENOMEM;

	cmd = (wmi_modem_power_state_cmd_param *)wmi_buf_data(buf);
	WMITLV_SET_HDR(&cmd->tlv_header,
		       WMITLV_TAG_STRUC_wmi_modem_power_state_cmd_param,
		       WMITLV_GET_STRUCT_TLVLEN(wmi_modem_power_state_cmd_param));
	cmd->modem_power_state = state;
	status = wmi_unified_cmd_send(wma->wmi_handle, buf, len,
				      WMI_MODEM_POWER_STATE_CMDID);
	if (QDF_IS_STATUS_ERROR(status)) {
		wmi_buf_free(buf);
		pr_warn("OPAIRSHARECOEXMODEM: state=%u mode=%u status=%d\n",
			state, mode, status);
		return -EIO;
	}

	if (mode >= 2) {
		struct pdev_params pparam = {0};

		pparam.param_id = WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM;
		pparam.param_value = off ? 0 : 1;
		s_ftdm = wmi_unified_pdev_param_send(wma->wmi_handle, &pparam,
						     WMA_WILDCARD_PDEV_ID);
	}

	if (mode >= 3) {
		struct coex_config_params cfg = {0};
		uint8_t vdev_id = snap->vdev_id;

		if (wma->interfaces && vdev_id < wma->max_bssid &&
		    wma->interfaces[vdev_id].vdev) {
			cfg.vdev_id = vdev_id;
			cfg.config_type = WMI_COEX_SET_TRAFFIC_SHAPING_MODE;
			cfg.config_arg1 = off ? 0 : 1;
			s_shape = wmi_unified_send_coex_config_cmd(wma->wmi_handle, &cfg);
		}

		s_ca = wma_enable_disable_caevent_ind(wma, off ? 0 : 1);

		if (snap->disable_mcc_tdm && wma->interfaces &&
		    vdev_id < wma->max_bssid && wma->interfaces[vdev_id].vdev) {
			memset(&cfg, 0, sizeof(cfg));
			cfg.vdev_id = vdev_id;
			cfg.config_type = WMI_COEX_CONFIG_COEX_ENABLE_MCC_TDM;
			cfg.config_arg1 = off ? 0 : 1;
			s_mcctdm = wmi_unified_send_coex_config_cmd(wma->wmi_handle,
								    &cfg);
		}
	}

	if (mode >= 4) {
		unsigned int delay = snap->chavd_delay;
		unsigned int pwr = snap->pwr_limit;
		struct pdev_params pparam = {0};

		if (delay > 0) {
			if (delay > 600)
				delay = 600;
			pparam.param_id = WMI_PDEV_PARAM_MWSCOEX_PCC_CHAVD_DELAY;
			pparam.param_value = off ? delay : 60;
			s_pcc = wmi_unified_pdev_param_send(wma->wmi_handle,
							    &pparam,
							    WMA_WILDCARD_PDEV_ID);
			pparam.param_id = WMI_PDEV_PARAM_MWSCOEX_SCC_CHAVD_DELAY;
			pparam.param_value = off ? delay : 120;
			s_scc = wmi_unified_pdev_param_send(wma->wmi_handle,
							    &pparam,
							    WMA_WILDCARD_PDEV_ID);
		}
		if (pwr >= 3 && pwr <= 21) {
			pparam.param_id = WMI_PDEV_PARAM_MWSCOEX_SET_5GNR_PWR_LIMIT;
			pparam.param_value = off ? pwr : 0;
			s_pwr = wmi_unified_pdev_param_send(wma->wmi_handle,
							    &pparam,
							    WMA_WILDCARD_PDEV_ID);
		}
	}

	pr_info("OPAIRSHARECOEXMODEM: state=%s mode=%u ftdm=%d shape=%d ca=%d mcctdm=%d pcc=%d scc=%d pwr=%d\n",
		off ? "OFF" : "ON", mode, s_ftdm, s_shape, s_ca, s_mcctdm,
		s_pcc, s_scc, s_pwr);
	return 0;
}

static void opairshare_coex_rso_pause(tp_wma_handle wma, uint8_t sta_vdev)
{
	QDF_STATUS status;

	if (!READ_ONCE(passthru_coex_pause_rso) || !wma || !wma->pdev ||
	    sta_vdev == WLAN_INVALID_VDEV_ID)
		return;
	if (atomic_xchg(&opairshare_coex_rso_paused, 1) != 0)
		return;
	opairshare_coex_rso_vdev = sta_vdev;
	status = wlan_cm_disable_rso(wma->pdev, sta_vdev,
				     RSO_PASSTHRU_SET_CHANNEL,
				     REASON_DRIVER_DISABLED);
	pr_info("OPAIRSHARECOEXRSO: PAUSE sta_vdev=%u status=%d\n",
		sta_vdev, status);
}

static void opairshare_coex_rso_restore(void)
{
	tp_wma_handle wma;
	uint8_t sta_vdev;
	QDF_STATUS status;

	if (atomic_xchg(&opairshare_coex_rso_paused, 0) == 0)
		return;
	sta_vdev = opairshare_coex_rso_vdev;
	opairshare_coex_rso_vdev = WLAN_INVALID_VDEV_ID;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (!wma || !wma->pdev || sta_vdev == WLAN_INVALID_VDEV_ID)
		return;
	status = wlan_cm_enable_rso(wma->pdev, sta_vdev,
				    RSO_PASSTHRU_SET_CHANNEL,
				    REASON_DRIVER_ENABLED);
	pr_info("OPAIRSHARECOEXRSO: RESTORE sta_vdev=%u status=%d\n",
		sta_vdev, status);
}

static void opairshare_coex_modem_restore(void)
{
	opairshare_coex_rso_restore();
	opairshare_mcc_quota_restore();
	if (atomic_xchg(&opairshare_coex_modem_suppressed, 0) == 1) {
		struct opairshare_coex_snap snap = opairshare_coex_saved;

		WRITE_ONCE(passthru_coex_modem_active, false);
		opairshare_send_modem_power_state(WMI_MODEM_STATE_ON, &snap);
	}
}

static int opairshare_coex_modem_active_set(const char *value,
					    const struct kernel_param *kp)
{
	tp_wma_handle wma;
	uint8_t pas_vdev = WLAN_INVALID_VDEV_ID, sta_vdev = WLAN_INVALID_VDEV_ID;
	uint32_t pas_freq = 0, sta_freq = 0;
	bool want;
	unsigned int mode, quota;
	int rc = kstrtobool(value, &want);

	if (rc)
		return rc;
	mode = READ_ONCE(passthru_coex_modem_mode);
	quota = READ_ONCE(passthru_mcc_quota);
	if (!want) {
		unsigned int idle_q = READ_ONCE(passthru_mcc_idle_quota);

		WRITE_ONCE(*(bool *)kp->arg, false);
		opairshare_coex_modem_restore();
		if (idle_q >= 20 && idle_q <= 50 && opairshare_passthru_is_active())
			opairshare_mcc_quota_apply(idle_q);
		return 0;
	}
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	if (wma)
		opairshare_find_active_vdevs(wma, &pas_vdev, &pas_freq,
					     &sta_vdev, &sta_freq);
	if (mode > 0 && atomic_xchg(&opairshare_coex_modem_suppressed, 1) == 0) {
		opairshare_coex_saved.mode = mode;
		opairshare_coex_saved.disable_mcc_tdm = READ_ONCE(passthru_coex_disable_mcc_tdm);
		opairshare_coex_saved.chavd_delay = READ_ONCE(passthru_coex_chavd_delay);
		opairshare_coex_saved.pwr_limit = READ_ONCE(passthru_coex_5gnr_pwr_limit);
		opairshare_coex_saved.vdev_id = (pas_vdev != WLAN_INVALID_VDEV_ID) ? pas_vdev : 0;
		rc = opairshare_send_modem_power_state(WMI_MODEM_STATE_OFF,
						       &opairshare_coex_saved);
		if (rc) {
			atomic_set(&opairshare_coex_modem_suppressed, 0);
			WRITE_ONCE(*(bool *)kp->arg, false);
			return rc;
		}
	}
	WRITE_ONCE(*(bool *)kp->arg, true);
	opairshare_coex_rso_pause(wma, sta_vdev);
	if (quota >= 20 && quota <= 80)
		opairshare_mcc_quota_apply(quota);
	else
		opairshare_mcc_quota_restore();
	return 0;
}

static const struct kernel_param_ops opairshare_coex_modem_active_ops = {
	.set = opairshare_coex_modem_active_set,
	.get = param_get_bool,
};
module_param_cb(passthru_coex_modem_active, &opairshare_coex_modem_active_ops,
		&passthru_coex_modem_active, 0644);
MODULE_PARM_DESC(passthru_coex_modem_active,
		 "Runtime trigger: 1=suppress WCI-2 & apply MCC quota during active AWDL transfer, 0=restore");

static unsigned int passthru_awdl_rate_mbps = 6;
static int opairshare_awdl_rate_set(const char *value, const struct kernel_param *kp)
{
	unsigned int rate;
	int rc = kstrtouint(value, 0, &rate);
	if (rc)
		return rc;
	switch (rate) {
	case 6: case 9: case 12: case 18: case 24: case 36: case 48: case 54:
		WRITE_ONCE(*(unsigned int *)kp->arg, rate);
		return 0;
	default:
		return -EINVAL;
	}
}
static const struct kernel_param_ops opairshare_awdl_rate_ops = {
	.set = opairshare_awdl_rate_set, .get = param_get_uint,
};
module_param_cb(passthru_awdl_rate_mbps, &opairshare_awdl_rate_ops,
		&passthru_awdl_rate_mbps, 0644);
MODULE_PARM_DESC(passthru_awdl_rate_mbps,
	"PAS AWDL WMI DATA-only OFDM rate; default is proven 6Mbps");
static enum rateid opairshare_awdl_rate_id(void)
{
	switch (READ_ONCE(passthru_awdl_rate_mbps)) {
	case 9: return RATEID_9MBPS;
	case 12: return RATEID_12MBPS;
	case 18: return RATEID_18MBPS;
	case 24: return RATEID_24MBPS;
	case 36: return RATEID_36MBPS;
	case 48: return RATEID_48MBPS;
	case 54: return RATEID_54MBPS;
	default: return RATEID_6MBPS;
	}
}

static bool passthru_awdl_host_seq;
module_param(passthru_awdl_host_seq, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_host_seq,
	"Opt-in explicit host sequence ownership for verified native AWDL RAW ABI");
#include "wma_opairshare_awdl_sequence.h"

static unsigned int passthru_awdl_attempts = 3;
static int opairshare_awdl_attempts_set(const char *value, const struct kernel_param *kp)
{
	unsigned int attempts;
	int rc = kstrtouint(value, 0, &attempts);
	if (rc)
		return rc;
	if (attempts < 1 || attempts > 7)
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, attempts);
	return 0;
}
static const struct kernel_param_ops opairshare_awdl_attempts_ops = {
	.set = opairshare_awdl_attempts_set, .get = param_get_uint,
};
module_param_cb(passthru_awdl_attempts, &opairshare_awdl_attempts_ops,
		&passthru_awdl_attempts, 0644);
MODULE_PARM_DESC(passthru_awdl_attempts,
	"AWDL unicast maximum WMI transmissions including first; 1..3, default3");
static u8 opairshare_awdl_attempts_snapshot(bool unicast)
{
	return unicast ? READ_ONCE(passthru_awdl_attempts) : 3;
}

/* ---- stage54-agg-core.h (inlined verbatim by stage54-agg.py) ---- */
/* SPDX-License-Identifier: GPL-2.0-only */
/* stage54: pure helpers for the OPAirShare AWDL bridge.
 *
 *   * classification of a queued AWDL QoS-data frame (A-MSDU eligibility and
 *     "plain TCP ACK" recognition),
 *   * the join rule that decides whether a queued frame may ride in the same
 *     A-MSDU as the frame at the head of the queue,
 *   * the A-MSDU subframe layout (IEEE 802.11-2016 9.3.2.2.2: DA | SA | Length
 *     big-endian | MSDU | pad to 4 between subframes, none after the last).
 *
 * This file is compiled twice from the SAME bytes: inside the kernel module
 * (stage54-agg.py inlines it into wma_opairshare_pas_mgmt.h) and by the host selftest
 * (stage54-agg-selftest.c).  It therefore uses nothing but uint*_t, size_t,
 * memcmp/memcpy/memset; the includer provides those.  No locking, no
 * allocation, no skb: callers hand it plain byte pointers.
 *
 * MSDU of an AWDL data frame, as seen on the air (STAGE54 capture dump):
 *     LLC/SNAP  aa aa 03 00 17 f2 08 00                       (8)
 *     AWDL hdr  03 04 <seq16 LE> 00 00 86 dd                   (8)
 *     IPv6 packet                                              (40 + ...)
 */
#ifndef STAGE54_AGG_CORE_H
#define STAGE54_AGG_CORE_H

#define OPAIRSHARE_AGG_QOS_HDR	26u	/* 802.11 QoS data header, no HTC */
#define OPAIRSHARE_AGG_SUB_HDR	14u	/* DA(6) SA(6) Length(2) */
#define OPAIRSHARE_AGG_LLC_LEN	8u
#define OPAIRSHARE_AGG_AWDL_LEN	8u
#define OPAIRSHARE_AGG_IPV6_LEN	40u
#define OPAIRSHARE_AGG_MAX_MSDU	2304u
/* Subframes per A-MSDU, hard ceiling.
 *
 * Was 5.  The ceiling is what a *submission* can carry, and a submission is
 * expensive: opairshare_tx_metrics showed 188564 native frames at 46.4 ms each
 * in wmi_prepare (the wait from handing the frame to WMI until the completion
 * callback), i.e. roughly one AWDL slot per WMI round trip.  Throughput here is
 * in-flight-bytes / that latency, so every extra subframe per submission is
 * payload that rides for free on a wait we were going to pay anyway.
 *
 * 8 also fits: at the VHT A-MSDU ceiling of 11454 octets, eight subframes of a
 * 1200-octet MSDU cost 26 + 8*(14+1200) + 7*2 = 9754 octets, so the byte budget
 * binds before this count does for anything below ~1400-octet MSDUs.
 * passthru_awdl_amsdu_max is 0644, so a run can still be walked back to 5 (or 2,
 * the reference driver's winning setting) without a rebuild.
 */
#define OPAIRSHARE_AGG_HARD_MAX	8u	/* subframes per A-MSDU, hard ceiling */
/* LLC + AWDL header + IPv6 + TCP with the 12-byte timestamp option */
#define OPAIRSHARE_AGG_PEEK		(OPAIRSHARE_AGG_LLC_LEN + OPAIRSHARE_AGG_AWDL_LEN + OPAIRSHARE_AGG_IPV6_LEN + 32u)

struct opairshare_agg_meta {
	uint8_t  eligible;	/* unicast AWDL QoS data that may be A-MSDU'd */
	uint8_t  ack_pure;	/* plain TCP ACK: no payload, no SACK, flags == ACK */
	uint8_t  ra[6];
	uint8_t  ta[6];
	uint8_t  qos[2];
	uint16_t msdu_len;	/* bytes following the 26-byte QoS header */
	uint8_t  flow[36];	/* IPv6 src + dst + TCP src/dst port */
	uint32_t ack_seq;
};

/* Subframe padding: aligns (14 + msdu_len) to 4; written BETWEEN subframes only. */
static inline unsigned int opairshare_agg_pad(unsigned int msdu_len)
{
	return (4u - ((OPAIRSHARE_AGG_SUB_HDR + msdu_len) & 3u)) & 3u;
}

static inline uint32_t opairshare_agg_be32(const uint8_t *p)
{
	return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
	       ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

/* h:      the 26-byte 802.11 header exactly as queued
 * peek:   the first peek_len (<= OPAIRSHARE_AGG_PEEK) bytes of the MSDU
 * msdu_len: total MSDU length (bytes after the 26-byte header)
 */
static inline void opairshare_agg_parse(const uint8_t *h, const uint8_t *peek,
				  size_t peek_len, size_t msdu_len,
				  struct opairshare_agg_meta *m)
{
	static const uint8_t llc[OPAIRSHARE_AGG_LLC_LEN] =
		{0xaa, 0xaa, 0x03, 0x00, 0x17, 0xf2, 0x08, 0x00};
	const uint8_t *awdl, *ip, *tcp;
	unsigned int doff;

	memset(m, 0, sizeof(*m));
	/* QoS data, to-DS/from-DS clear, unprotected, no +HTC/order bit. */
	if (h[0] != 0x88 || h[1] != 0x00)
		return;
	if (h[4] & 1u)			/* group-addressed: never aggregated */
		return;
	if (msdu_len < OPAIRSHARE_AGG_LLC_LEN + OPAIRSHARE_AGG_AWDL_LEN ||
	    msdu_len > OPAIRSHARE_AGG_MAX_MSDU)
		return;
	if (peek_len < OPAIRSHARE_AGG_LLC_LEN + OPAIRSHARE_AGG_AWDL_LEN ||
	    memcmp(peek, llc, sizeof(llc)))
		return;
	memcpy(m->ra, h + 4, 6);
	memcpy(m->ta, h + 10, 6);
	m->qos[0] = h[24];
	m->qos[1] = h[25];
	m->msdu_len = (uint16_t)msdu_len;
	m->eligible = 1;

	/* Plain-TCP-ACK recognition (used only by the ACK filter). */
	if (peek_len < OPAIRSHARE_AGG_LLC_LEN + OPAIRSHARE_AGG_AWDL_LEN + OPAIRSHARE_AGG_IPV6_LEN + 20u)
		return;
	awdl = peek + OPAIRSHARE_AGG_LLC_LEN;
	if (awdl[0] != 0x03 || awdl[1] != 0x04 || awdl[6] != 0x86 || awdl[7] != 0xdd)
		return;
	ip = awdl + OPAIRSHARE_AGG_AWDL_LEN;
	if ((ip[0] >> 4) != 6 || ip[6] != 6)	/* IPv6, next header TCP */
		return;
	tcp = ip + OPAIRSHARE_AGG_IPV6_LEN;
	doff = (unsigned int)(tcp[12] >> 4) * 4u;
	if (doff != 20u && doff != 32u)
		return;
	if (peek_len < OPAIRSHARE_AGG_LLC_LEN + OPAIRSHARE_AGG_AWDL_LEN + OPAIRSHARE_AGG_IPV6_LEN + doff)
		return;
	/* Only NOP NOP TIMESTAMP: any SACK/other option keeps the ACK untouched. */
	if (doff == 32u && !(tcp[20] == 1 && tcp[21] == 1 && tcp[22] == 8 && tcp[23] == 10))
		return;
	if (tcp[13] != 0x10)			/* flags must be exactly ACK */
		return;
	if ((((unsigned int)ip[4] << 8) | ip[5]) != doff)	/* no TCP payload */
		return;
	if (msdu_len != OPAIRSHARE_AGG_LLC_LEN + OPAIRSHARE_AGG_AWDL_LEN + OPAIRSHARE_AGG_IPV6_LEN + doff)
		return;
	memcpy(m->flow, ip + 8, 32);		/* src + dst address */
	memcpy(m->flow + 32, tcp, 4);		/* src + dst port */
	m->ack_seq = opairshare_agg_be32(tcp + 8);
	m->ack_pure = 1;
}

/* May `cand` follow the frames already gathered?  Returns the new body length
 * (everything after the 26-byte header) or 0 if not.
 *   n_have      subframes already in the aggregate (>= 1, the leader counts)
 *   body_have   body length so far (last subframe unpadded)
 *   last_len    MSDU length of the last gathered subframe
 * Order is preserved by the caller stopping at the first refusal.
 */
static inline uint32_t opairshare_agg_join(const struct opairshare_agg_meta *lead,
				     const struct opairshare_agg_meta *cand,
				     unsigned int n_have, uint32_t body_have,
				     unsigned int last_len, unsigned int max_n,
				     uint32_t max_mpdu)
{
	uint32_t body;

	if (!lead->eligible || !cand->eligible || n_have >= max_n ||
	    n_have >= OPAIRSHARE_AGG_HARD_MAX)
		return 0;
	if (memcmp(cand->ra, lead->ra, 6) || memcmp(cand->ta, lead->ta, 6) ||
	    cand->qos[0] != lead->qos[0] || cand->qos[1] != lead->qos[1])
		return 0;
	body = body_have + opairshare_agg_pad(last_len) + OPAIRSHARE_AGG_SUB_HDR + cand->msdu_len;
	if (OPAIRSHARE_AGG_QOS_HDR + body > max_mpdu)
		return 0;
	return body;
}

/* Write DA | SA | Length(big-endian) of one subframe.  14 bytes. */
static inline void opairshare_agg_put_subhdr(uint8_t *p, const uint8_t *da,
				       const uint8_t *sa, unsigned int msdu_len)
{
	memcpy(p, da, 6);
	memcpy(p + 6, sa, 6);
	p[12] = (uint8_t)(msdu_len >> 8);
	p[13] = (uint8_t)(msdu_len & 0xff);
}

/* Offset of subframe i's header inside the body, and the body length.
 * Returns 0 for an invalid request.
 */
static inline uint32_t opairshare_agg_layout(const uint16_t *msdu_len, unsigned int n,
				       uint32_t *off)
{
	uint32_t pos = 0;
	unsigned int i;

	if (!n || n > OPAIRSHARE_AGG_HARD_MAX)
		return 0;
	for (i = 0; i < n; i++) {
		if (!msdu_len[i] || msdu_len[i] > OPAIRSHARE_AGG_MAX_MSDU)
			return 0;
		off[i] = pos;
		pos += OPAIRSHARE_AGG_SUB_HDR + msdu_len[i];
		if (i + 1 < n)
			pos += opairshare_agg_pad(msdu_len[i]);
	}
	return pos;
}

/* A queued pure ACK `older` is redundant once `newer` of the same flow, same
 * link addresses and a strictly larger cumulative ACK number is queued behind
 * it.  Equal ACK numbers (duplicate ACKs, window updates) are never dropped.
 */
static inline int opairshare_ackf_redundant(const struct opairshare_agg_meta *older,
				      const struct opairshare_agg_meta *newer)
{
	return older->ack_pure && newer->ack_pure &&
	       !memcmp(older->flow, newer->flow, sizeof(older->flow)) &&
	       !memcmp(older->ra, newer->ra, 6) && !memcmp(older->ta, newer->ta, 6) &&
	       (int32_t)(newer->ack_seq - older->ack_seq) > 0;
}

#endif /* STAGE54_AGG_CORE_H */

/* ---- end stage54-agg-core.h ---- */

struct opairshare_bridge_item {
	struct list_head list;
	/* stage54: queued-frame classification (A-MSDU eligibility, plain ACK) */
	struct opairshare_agg_meta agg;
	struct sk_buff *skb;
	struct wlan_objmgr_vdev *vdev;
	uint16_t radiotap_len;
	uint16_t freq;
	bool sequence_valid;
	u16 sequence_control;
	u8 awdl_attempts;
	u64 trace_id, trace_epoch, trace_enqueued, trace_dequeued;
	u64 metric_enqueued, metric_dequeued, metric_entered;
	bool metric_data, metric_native;
	/* Resubmit state; unused unless passthru_awdl_retry. */
	qdf_nbuf_t fw_buf;
	u64 first_submit_ns;
	u8 retries;
};
static DEFINE_SPINLOCK(opairshare_bridge_lock);
static DEFINE_MUTEX(opairshare_bridge_lifecycle);
static LIST_HEAD(opairshare_bridge_queue);
static DECLARE_WAIT_QUEUE_HEAD(opairshare_bridge_wait);
static struct workqueue_struct *opairshare_bridge_wq;
static struct workqueue_struct *opairshare_ba_wq;
static uint8_t opairshare_bridge_id = WLAN_INVALID_VDEV_ID;
static uint16_t opairshare_bridge_freq;
static bool opairshare_bridge_accepting;
static atomic64_t opairshare_bridge_pending = ATOMIC64_INIT(0);
static atomic64_t opairshare_bridge_accepted = ATOMIC64_INIT(0);
static atomic64_t opairshare_bridge_submitted = ATOMIC64_INIT(0);
static atomic64_t opairshare_bridge_completed = ATOMIC64_INIT(0);
static atomic64_t opairshare_bridge_dropped = ATOMIC64_INIT(0);
static atomic64_t opairshare_bridge_last_status = ATOMIC64_INIT(-1);
static void opairshare_bridge_worker(struct work_struct *work);
static DECLARE_WORK(opairshare_bridge_work, opairshare_bridge_worker);
static struct hrtimer opairshare_collect_timer;
static enum hrtimer_restart opairshare_collect_expire(struct hrtimer *timer)
{
    unsigned long flags;
    (void)timer;
    spin_lock_irqsave(&opairshare_bridge_lock, flags);
    if (opairshare_bridge_wq && opairshare_bridge_accepting)
        queue_work(opairshare_bridge_wq, &opairshare_bridge_work);
    spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
    return HRTIMER_NORESTART;
}


static int opairshare_bridge_count_get(char *buf, const struct kernel_param *kp)
{
	return scnprintf(buf, 32, "%lld\n",
		(long long)atomic64_read((atomic64_t *)kp->arg));
}
static const struct kernel_param_ops opairshare_bridge_count_ops = { .get = opairshare_bridge_count_get };
module_param_cb(opairshare_bridge_pending, &opairshare_bridge_count_ops, &opairshare_bridge_pending, 0444);
module_param_cb(opairshare_bridge_accepted, &opairshare_bridge_count_ops, &opairshare_bridge_accepted, 0444);
module_param_cb(opairshare_bridge_submitted, &opairshare_bridge_count_ops, &opairshare_bridge_submitted, 0444);
module_param_cb(opairshare_bridge_completed, &opairshare_bridge_count_ops, &opairshare_bridge_completed, 0444);
module_param_cb(opairshare_bridge_dropped, &opairshare_bridge_count_ops, &opairshare_bridge_dropped, 0444);
module_param_cb(opairshare_bridge_last_status, &opairshare_bridge_count_ops, &opairshare_bridge_last_status, 0444);

/* Bounded driver-level resubmit of a failed AWDL TX. Off by default. */
static bool passthru_awdl_retry;
module_param(passthru_awdl_retry, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_retry,
	"Resubmit a failed AWDL TX with the same 802.11 sequence instead of dropping it");
static unsigned int passthru_awdl_retry_max = 8;
module_param(passthru_awdl_retry_max, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_retry_max, "Max driver-level resubmits per frame");
static unsigned int passthru_awdl_retry_budget_ms = 500;
module_param(passthru_awdl_retry_budget_ms, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_retry_budget_ms,
	"Wall-clock budget per frame measured from its first submit");
/* Firmware WMI management-TX completion status (WMI_MGMT_TX_COMP_STATUS_TYPE).
 * 0 = COMPLETE_OK, 1 = DISCARD (permanent failure), 2 = INSPECT,
 * 3 = COMPLETE_NO_ACK (retries exhausted, no 802.11 ACK). Only NO_ACK is a
 * transient air failure; everything else must be dropped, never resubmitted.
 */
#define OPAIRSHARE_MGMT_TX_COMP_OK 0
#define OPAIRSHARE_MGMT_TX_COMP_NO_ACK 3
/* Queue occupancy thresholds. Previously hardcoded 32/16; exposed so the
 * host-side feeding limit can be measured instead of assumed.
 */
static unsigned int passthru_awdl_capacity = 32;
module_param(passthru_awdl_capacity, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_capacity, "Accepted-but-unfinished frame cap before backpressure stops the queue");
static unsigned int passthru_awdl_lowmark = 16;
module_param(passthru_awdl_lowmark, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_lowmark, "Pending level at or below which a paused queue is woken");
static atomic64_t opairshare_bridge_retried = ATOMIC64_INIT(0);
static atomic64_t opairshare_bridge_retry_gaveup = ATOMIC64_INIT(0);
module_param_cb(opairshare_bridge_retried, &opairshare_bridge_count_ops, &opairshare_bridge_retried, 0444);
module_param_cb(opairshare_bridge_retry_gaveup, &opairshare_bridge_count_ops, &opairshare_bridge_retry_gaveup, 0444);

/* Diagnostic: rewrite the AWDL data frame QoS control ACK policy.
 * 0 = leave the frame untouched (default), 1 = No Ack, 3 = Block Ack.
 * Rationale: a failed frame costs ~38 ms (4 attempts) while a successful one
 * costs ~7 ms, and the air time at 54 Mbps is only ~0.3 ms, so most of the
 * per-frame firmware cost is not air. If that cost is ACK waiting, removing
 * the ACK requirement should raise the firmware's service rate.
 */
/* Diagnostic: present each AWDL data payload as a single-subframe A-MSDU.
 * The measured ceiling on this path is ~210 FRAMES/second regardless of frame
 * size (a 114-byte ACK phase and a 1492-byte data phase both run at the same
 * frame rate), so bytes-per-frame is the only remaining throughput lever. This
 * probe first tests whether the peer accepts A-MSDU framing at all.
 */
/* Diagnostic: rewrite the AWDL data frame's QoS TID.
 * The phone's WMI management path is measured at ~210 frames/second. If the
 * firmware's management queue is per-TID, interleaving TIDs would multiply the
 * rate; if it is global, it would not. -1 = leave the frame untouched,
 * 0..7 = force that TID, 100 = round-robin across all eight.
 */
static int passthru_awdl_tid = -1;
module_param(passthru_awdl_tid, int, 0644);
MODULE_PARM_DESC(passthru_awdl_tid,
	"Diagnostic: force/round-robin the AWDL data QoS TID (-1=leave, 0-7, 100=rr)");
static atomic_t opairshare_awdl_tid_rr = ATOMIC_INIT(0);
/* stage54 A-MSDU control.
 *   0  off: byte-identical to the stage48 candidate.
 *   1  wrap each frame whose result still fits passthru_awdl_amsdu_bytes as a
 *      one-subframe A-MSDU.  Pure acceptance probe, never faster by itself.
 *   2  merge frames that are ALREADY queued for the same peer/TID into one
 *      multi-subframe A-MSDU (never waits for more, so it adds no latency).
 */
static unsigned int passthru_awdl_amsdu;
static unsigned int passthru_awdl_amsdu_max = 2;
static unsigned int passthru_awdl_amsdu_bytes = 3200;
static bool passthru_awdl_ackfilter;
static int opairshare_amsdu_mode_set(const char *value, const struct kernel_param *kp)
{
	unsigned int v;
	int rc = kstrtouint(value, 0, &v);

	if (rc)
		return rc;
	if (v > 2)
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, v);
	return 0;
}
static int opairshare_amsdu_max_set(const char *value, const struct kernel_param *kp)
{
	unsigned int v;
	int rc = kstrtouint(value, 0, &v);

	if (rc)
		return rc;
	if (v < 2 || v > OPAIRSHARE_AGG_HARD_MAX)
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, v);
	return 0;
}
/* Largest A-MSDU this parameter will accept, in octets of the finished MPDU
 * (26-octet QoS header + 14-octet subframe header + subframe payload).
 *
 * 7935 was the HT ceiling and stayed there long after the data path stopped
 * being HT: phy=2 is WMI_RATE_PREAMBLE_HT, whose MPDU cannot exceed 4095
 * octets on the air, so anything above 7935 was refuse-to-set rather than
 * refuse-to-send.  With phy=3 (VHT) the binding limit is 802.11-2016's A-MSDU
 * maximum of 11454, and every frame left at 7935 is a frame whose tail was
 * dropped on the floor (`followers_dropped`) instead of being carried.
 *
 * OPAIRSHARE_AMSDU_MAX_MSDU still caps a single subframe at 2304 octets -- that
 * one is the spec's MSDU limit and is correct at every PHY -- so raising this
 * bound only lets *more* subframes fit, never a larger one.
 */
#define OPAIRSHARE_AMSDU_BYTES_MAX 11454

static int opairshare_amsdu_bytes_set(const char *value, const struct kernel_param *kp)
{
	unsigned int v;
	int rc = kstrtouint(value, 0, &v);

	if (rc)
		return rc;
	if (v < 128 || v > OPAIRSHARE_AMSDU_BYTES_MAX)
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, v);
	return 0;
}
static const struct kernel_param_ops opairshare_amsdu_mode_ops = {
	.set = opairshare_amsdu_mode_set, .get = param_get_uint,
};
static const struct kernel_param_ops opairshare_amsdu_max_ops = {
	.set = opairshare_amsdu_max_set, .get = param_get_uint,
};
static const struct kernel_param_ops opairshare_amsdu_bytes_ops = {
	.set = opairshare_amsdu_bytes_set, .get = param_get_uint,
};
module_param_cb(passthru_awdl_amsdu, &opairshare_amsdu_mode_ops, &passthru_awdl_amsdu, 0644);
MODULE_PARM_DESC(passthru_awdl_amsdu,
	"A-MSDU: 0=off, 1=wrap small frames as 1-subframe A-MSDU (probe), 2=merge already-queued frames");
module_param_cb(passthru_awdl_amsdu_max, &opairshare_amsdu_max_ops, &passthru_awdl_amsdu_max, 0644);
MODULE_PARM_DESC(passthru_awdl_amsdu_max, "Max MSDUs per A-MSDU in mode 2 (2..8)");
module_param_cb(passthru_awdl_amsdu_bytes, &opairshare_amsdu_bytes_ops, &passthru_awdl_amsdu_bytes, 0644);
MODULE_PARM_DESC(passthru_awdl_amsdu_bytes, "Max MPDU bytes (802.11 header + subframes) of an A-MSDU (128..7935)");
module_param(passthru_awdl_ackfilter, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_ackfilter,
	"Drop a queued plain TCP ACK once a newer ACK of the same flow is queued behind it");
/* PHY for AWDL data frames.  0 = legacy OFDM at passthru_awdl_rate_mbps (unchanged).
 * 2 = HT, 3 = VHT, 4 = HE: the WMI TX params carry MASKS (preamble, MCS, NSS) the
 * firmware may pick from, so this only requests a rate class; it does not prove it
 * was used.  Needed because a non-HT PPDU may not carry an MPDU above 2346 octets.
 */
static unsigned int passthru_awdl_phy;
/* 4 = VHT 16-QAM 2SS.  The radio has no rate adaptation for these frames:
 * the mask handed to the firmware is a single bit, so whatever index is set
 * here is what every frame uses.  Measured on 5745 MHz next to a co-channel
 * STA, MCS 8 (256-QAM 2SS) lost ~21% of segments over the air and pinned TCP
 * at 66 KB/s, while MCS 4 lost 0.9% and carried 1.0-2.2 MB/s.  Higher indices
 * only pay off when nothing else is on the channel.
 */
static unsigned int passthru_awdl_mcs = 4;
/* Accepted PHY classes, as WMI preamble indices (WMI_RATE_PREAMBLE):
 *   0 OFDM, 2 HT, 3 VHT, 4 HE.
 * The value is used as BIT(v) in tx_send_params.preamble_type, so it has to be
 * the preamble index itself, not an opaque label.
 *
 * 4 is HE and not EHT, despite HE and EHT holding 3 and 4 in the wondertap
 * enum.  Those two scales disagree from HE onwards: WMI_RATE_PREAMBLE is
 * OFDM=0 CCK=1 HT=2 VHT=3 HE=4 EHT=5, while wondertap's own list is
 * LEGACY=0 HT=1 VHT=2 HE=3 EHT=4.  They coincide only at the two values this
 * parameter has always accepted (2 and 3), which is why the mismatch was
 * invisible until now.
 *
 * EHT is refused on purpose rather than admitted and silently dropped:
 * preamble_type is a 5-bit field (WMI_TX_SEND_PARAM_PREAMBLE_SET(dword1, 15, 5)),
 * so EHT would need BIT(5) = 32 and the field cannot hold it.  A 32 written
 * there masks to 0, i.e. "firmware picks", which looks like success and is not.
 * The working EHT channel is wmi_vdev_param_fixed_rate, where
 * wlan_hdd_wondertap.c maps WONDERTAP_RATE_PREAMBLE_EHT onto
 * WMI_RATE_PREAMBLE_EHT through ASSEMBLE_RATECODE_V1 -- the preamble lives at
 * bit 8 there and has the room.
 */
static int opairshare_phy_set(const char *value, const struct kernel_param *kp)
{
	unsigned int v;
	int rc = kstrtouint(value, 0, &v);

	if (rc)
		return rc;
	if (v != 0 && v != 2 && v != 3 && v != 4)
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, v);
	return 0;
}
/* MCS ceilings by preamble: HT 7, VHT 9, HE 11.  The index is used as
 * BIT(v) in tx_send_params.mcs_mask, a 12-bit field, so 11 fits.  An index
 * above the chosen preamble's ceiling is not rejected per-preamble here --
 * this setter has no reliable view of the PHY that will finally be used --
 * but the firmware will not honour it, and opairshare_ba_stats/passthru_awdl
 * telemetry is where that shows up.
 */
static int opairshare_mcs_set(const char *value, const struct kernel_param *kp)
{
	unsigned int v;
	int rc = kstrtouint(value, 0, &v);

	if (rc)
		return rc;
	if (v > 11)
		return -EINVAL;
	WRITE_ONCE(*(unsigned int *)kp->arg, v);
	return 0;
}
static const struct kernel_param_ops opairshare_phy_ops = {
	.set = opairshare_phy_set, .get = param_get_uint,
};
static const struct kernel_param_ops opairshare_mcs_ops = {
	.set = opairshare_mcs_set, .get = param_get_uint,
};
module_param_cb(passthru_awdl_phy, &opairshare_phy_ops, &passthru_awdl_phy, 0644);
MODULE_PARM_DESC(passthru_awdl_phy,
	"AWDL data PHY class as WMI preamble index: 0=legacy OFDM (default), 2=HT, 3=VHT, 4=HE (not EHT: see the note above opairshare_phy_set)");
module_param_cb(passthru_awdl_mcs, &opairshare_mcs_ops, &passthru_awdl_mcs, 0644);
MODULE_PARM_DESC(passthru_awdl_mcs,
	"MCS index requested when passthru_awdl_phy is 2, 3 or 4 (0..11; ceilings HT 7, VHT 9, HE 11)");

/* A-MSDU geometry, 802.11-2016 9.3.2.2.2 (802.11-2012 8.3.2.2 for the byte
 * order). A subframe is DA(6) | SA(6) | Length(2) | MSDU | pad(0-3); the
 * Length carries the MSDU length and is ordered like an IEEE 802.3 length
 * field, i.e. most significant octet first; padding 4-aligns the whole
 * subframe and exists only between subframes, never after the last one.
 */
#define OPAIRSHARE_AMSDU_SUBFRAME_HDR	14
#define OPAIRSHARE_AMSDU_MAX_PAD	3
#define OPAIRSHARE_AMSDU_MAX_MSDU	2304
/* Space the wrapper can add for n subframes: one header each, plus the pad
 * that separates consecutive subframes. n = 1 costs 14; the previous "+16"
 * was one octet short of the 14 + 3 the old code could actually write.
 */
#define OPAIRSHARE_AMSDU_OVERHEAD(n)	((n) * OPAIRSHARE_AMSDU_SUBFRAME_HDR + \
				 ((n) - 1) * OPAIRSHARE_AMSDU_MAX_PAD)
/* Does NOT cap how many subframes we aggregate -- that is passthru_awdl_amsdu_max,
 * itself capped by OPAIRSHARE_AGG_HARD_MAX (8). This constant only reserves slack
 * in front of cds_packet_alloc() for the single-subframe wrap below, which is the
 * most any one item can add beyond a length that already counted its own overhead:
 * opairshare_agg_total() returns QoS(26) + layout(n), so the n>1 path needs no extra
 * room and the n==0 path adds exactly OPAIRSHARE_AMSDU_OVERHEAD(1) = 14.
 * Raising this number buys nothing; it is 1 because 1 is the true requirement.
 */
#define OPAIRSHARE_AMSDU_MAX_SUBFRAMES	1
static unsigned int passthru_awdl_ack_policy;
module_param(passthru_awdl_ack_policy, uint, 0644);
MODULE_PARM_DESC(passthru_awdl_ack_policy,
	"Diagnostic: rewrite AWDL data QoS ACK policy (0=leave, 1=no-ack, 3=block-ack)");

#include "wma_opairshare_metrics.h"
#include "wma_opairshare_awdl_trace.h"
#include "wma_opairshare_awdl_target.h"
static bool opairshare_rx_filter_armed;
static void opairshare_flow_maybe_wake_locked(void);
#include "wma_opairshare_channel_state.h"
#include "wma_opairshare_flow_control.h"
static bool passthru_awdl_rx_auto;
module_param(passthru_awdl_rx_auto, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_rx_auto, "Automatic RX match; fixed149/44; rearm requires confirmed clean lifecycle");
static bool passthru_awdl_rx_rearm;
module_param(passthru_awdl_rx_rearm, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_rx_rearm, "Reuse normal RX sessions after real delete and host teardown; uncertain replies quarantine");
static bool passthru_bridge_drop_preassoc_data = true;
module_param(passthru_bridge_drop_preassoc_data, bool, 0644);
MODULE_PARM_DESC(passthru_bridge_drop_preassoc_data,
	"Drop pre-assoc unicast QoS Data (fc=0088) after peer learn/ensure so it cannot HoL-block WMI_MGMT_TX/ADDBA Response");
#include "wma_opairshare_awdl_rx_mac_filter.h"

/* Fixed149 profile: this does not establish general hopping support. */
void opairshare_pas_rx_order_end(const u8 *peer);
int opairshare_pas_mgmt_stop(uint8_t id);
void opairshare_pas_mgmt_abandon(uint8_t id);
static unsigned int opairshare_rx_fixed_bandwidth;
static bool opairshare_rx_fixed_bandwidth_valid;

/* 1=legacy setup untouched; 0=bridge drained/cleared; negative=retain resources. */
int opairshare_pas_rx_setup_abort(u8 id)
{
	if (!passthru_awdl_rx_auto)
		return 1;
	return opairshare_pas_mgmt_stop(id);
}

int opairshare_pas_rx_fixed_channel(u8 id, u16 freq, unsigned int bandwidth)
{
	unsigned long flags;
	bool bridge_ok = false, armed = false, bw_match = false;
	bool filter_ok = false;
	int rc = 0;

	if (!passthru_awdl_rx_auto)
		return 0;
	if (freq != 5745 && freq != 5220) {
		pr_info("OPAIRSHARERXAUTO: unsupported request freq=%u bandwidth_enum=%u\n", freq, bandwidth);
		return -EOPNOTSUPP;
	}
	mutex_lock(&opairshare_bridge_lifecycle);
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (opairshare_bridge_wq && opairshare_bridge_id != id)
		rc = -EINVAL;
	else if (opairshare_channel_fault || opairshare_channel_busy || READ_ONCE(opairshare_target_fault))
		rc = -EIO;
	else {
		bridge_ok = (opairshare_bridge_freq == freq && opairshare_bridge_accepting);
		bw_match = (opairshare_rx_fixed_bandwidth_valid &&
			    bandwidth == opairshare_rx_fixed_bandwidth);
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	if (!rc) {
		spin_lock_irqsave(&opairshare_rx_filter_lock, flags);
		armed = opairshare_rx_filter_armed;
		filter_ok = opairshare_rx_filter_active && !opairshare_rx_filter_fault &&
			    !opairshare_rx_filter_pending && opairshare_rx_filter_id == id &&
			    opairshare_rx_filter_freq == freq;
		spin_unlock_irqrestore(&opairshare_rx_filter_lock, flags);
		if (armed)
			rc = (bridge_ok && filter_ok) ? (bw_match ? 1 : 0) : -EIO;
	}
	mutex_unlock(&opairshare_bridge_lifecycle);
	return rc;
}

/* Record the width the radio actually ended up on after a real channel change.
 * Without this the shortcut above keeps comparing against the width the session
 * was born with, so the next set_freq for the same frequency is answered
 * "already there" and the radio silently stays where it was -- the split
 * between the announced channel and the real one this file exists to prevent,
 * reintroduced through a stale width instead of a constant.
 */
void opairshare_pas_rx_note_bandwidth(unsigned int bandwidth)
{
	unsigned long flags;

	mutex_lock(&opairshare_bridge_lifecycle);
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	opairshare_rx_fixed_bandwidth = bandwidth;
	opairshare_rx_fixed_bandwidth_valid = true;
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	mutex_unlock(&opairshare_bridge_lifecycle);
	pr_info("OPAIRSHARERXWIDTH: recorded bandwidth_enum=%u\n", bandwidth);
}

int opairshare_pas_rx_auto_start(u8 id, u16 freq, unsigned int bandwidth)
{
	unsigned long flags;
	int rc;
	if (!passthru_awdl_rx_auto)
		return 0;
	rc = opairshare_pas_rx_fixed_channel(id, freq, bandwidth);
	if (rc == 1)
		return 0;
	if (!rc)
		rc = opairshare_rx_filter_set("1", NULL);
	if (!rc) {
		mutex_lock(&opairshare_bridge_lifecycle);
		spin_lock_irqsave(&opairshare_bridge_lock, flags);
		opairshare_rx_fixed_bandwidth = bandwidth;
		opairshare_rx_fixed_bandwidth_valid = true;
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		mutex_unlock(&opairshare_bridge_lifecycle);
	}
	if (rc) {
		mutex_lock(&opairshare_bridge_lifecycle);
		spin_lock_irqsave(&opairshare_bridge_lock, flags);
		opairshare_bridge_accepting = false;
		opairshare_channel_fault = true;
		opairshare_channel_error = rc;
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		mutex_unlock(&opairshare_bridge_lifecycle);
	}
	pr_info("OPAIRSHARERXAUTO: start vdev=%u freq=%u bandwidth_enum=%u rc=%d active=%u used=%u\n",
		id, freq, bandwidth, rc, opairshare_rx_filter_active, opairshare_rx_filter_used);
	return rc;
}


static void opairshare_bridge_done(void)
{
	unsigned long flags;
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	atomic64_dec(&opairshare_bridge_pending);
	opairshare_flow_maybe_wake_locked();
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	wake_up_all(&opairshare_bridge_wait);
	/* Every accepted packet pins this module until cancelled/completed. */
	module_put(THIS_MODULE);
}

/* Driver-level resubmit. The completion callback receives only buf, so
 * ownership is registered before the submit and resolved before the buffer is
 * freed. A resubmit reuses item->sequence_control, so the frame leaves with
 * the same 802.11 sequence and the peer's duplicate detection still applies.
 */
#define OPAIRSHARE_BRIDGE_INFLIGHT_SLOTS 64
static struct opairshare_bridge_item *opairshare_bridge_inflight[OPAIRSHARE_BRIDGE_INFLIGHT_SLOTS];

static bool opairshare_bridge_inflight_add_locked(struct opairshare_bridge_item *item, qdf_nbuf_t buf)
{
	unsigned int i;
	for (i = 0; i < OPAIRSHARE_BRIDGE_INFLIGHT_SLOTS; i++) {
		if (!opairshare_bridge_inflight[i]) {
			opairshare_bridge_inflight[i] = item;
			item->fw_buf = buf;
			return true;
		}
	}
	return false;
}

static bool opairshare_bridge_inflight_drop_locked(struct opairshare_bridge_item *item)
{
	unsigned int i;
	for (i = 0; i < OPAIRSHARE_BRIDGE_INFLIGHT_SLOTS; i++) {
		if (opairshare_bridge_inflight[i] == item) {
			opairshare_bridge_inflight[i] = NULL;
			item->fw_buf = NULL;
			return true;
		}
	}
	return false;
}

static struct opairshare_bridge_item *opairshare_bridge_inflight_take_locked(qdf_nbuf_t buf)
{
	unsigned int i;
	for (i = 0; i < OPAIRSHARE_BRIDGE_INFLIGHT_SLOTS; i++) {
		struct opairshare_bridge_item *item = opairshare_bridge_inflight[i];
		if (item && item->fw_buf == buf) {
			opairshare_bridge_inflight[i] = NULL;
			item->fw_buf = NULL;
			return item;
		}
	}
	return NULL;
}

/* Exactly one terminal per item: releases the skb, the vdev reference and the
 * module reference, then settles pending. Callers must not hold the lock.
 */
static void opairshare_bridge_finish(struct opairshare_bridge_item *item, bool consumed)
{
	if (consumed) {
		consume_skb(item->skb);
	} else {
		atomic64_inc(&opairshare_bridge_dropped);
		dev_kfree_skb_any(item->skb);
	}
	wlan_objmgr_vdev_release_ref(item->vdev, WLAN_MGMT_NB_ID);
	kfree(item);
	opairshare_bridge_done();
}

static bool opairshare_bridge_retry_admit(struct opairshare_bridge_item *item)
{
	if (!READ_ONCE(passthru_awdl_retry))
		return false;
	/* Reusing the sequence is what makes this a link-layer retransmission
	 * rather than a second frame. Without host sequence ownership a resubmit
	 * would be delivered as new data, so refuse instead of guessing.
	 */
	if (!READ_ONCE(passthru_awdl_host_seq))
		return false;
	if (item->retries >= READ_ONCE(passthru_awdl_retry_max))
		return false;
	if (ktime_get_ns() - item->first_submit_ns >
	    (u64)READ_ONCE(passthru_awdl_retry_budget_ms) * NSEC_PER_MSEC)
		return false;
	return true;
}

/* Put the frame back at the head of the queue. No timer: a failed frame's
 * firmware round trip already spaces attempts by tens of milliseconds, which
 * is the scale of the observed peer absence, and the item stays on the normal
 * queue so Stop still drains it.
 */
static void opairshare_bridge_requeue(struct opairshare_bridge_item *item)
{
	unsigned long flags;
	bool ok;

	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	ok = opairshare_bridge_accepting && opairshare_bridge_wq;
	if (ok) {
		/* Re-enter the queue accounting only when actually requeued, and
		 * submit work while holding bridge_lock so stop cannot destroy wq.
		 */
		opairshare_metric_accept(item, item->metric_data);
		item->metric_native = false;
		list_add(&item->list, &opairshare_bridge_queue);
		queue_work(opairshare_bridge_wq, &opairshare_bridge_work);
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	if (!ok)
		opairshare_bridge_finish(item, false);
}

static QDF_STATUS opairshare_bridge_complete(void *context, qdf_nbuf_t buf,
				       uint32_t status, void *params)
{
	struct opairshare_bridge_item *item;
	unsigned long flags;

	opairshare_metric_remove(buf, false, status);
	opairshare_trace_remove(buf, false, status);
	atomic64_set(&opairshare_bridge_last_status, status);
	atomic64_inc(&opairshare_bridge_completed);
	pr_info_ratelimited("OPAIRSHAREBRIDGECOMP: status=%u len=%lu\n", status, qdf_nbuf_len(buf));
	/* Resolve ownership before freeing buf: the address may be reused. */
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	item = opairshare_bridge_inflight_take_locked(buf);
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	cds_packet_free(buf);
	if (!item) {
		/* Retry off, or a frame that was never tracked. */
		opairshare_bridge_done();
		return QDF_STATUS_SUCCESS;
	}
	if (status == OPAIRSHARE_MGMT_TX_COMP_NO_ACK && opairshare_bridge_retry_admit(item)) {
		item->retries++;
		atomic64_inc(&opairshare_bridge_retried);
		pr_info_ratelimited("OPAIRSHAREBRIDGERETRY: retry=%u status=%u len=%u\n",
				    item->retries, status, item->skb->len);
		opairshare_bridge_requeue(item);
		return QDF_STATUS_SUCCESS;
	}
	if (status != OPAIRSHARE_MGMT_TX_COMP_OK)
		atomic64_inc(&opairshare_bridge_retry_gaveup);
	opairshare_bridge_finish(item, status == OPAIRSHARE_MGMT_TX_COMP_OK);
	return QDF_STATUS_SUCCESS;
}

/* ---- stage54: A-MSDU coalescing and redundant-ACK filter ---- */

/* Stage62 experiments: default preserves existing non-waiting, 1SS TX.
 *
 * 2026-11-30 实测（真机，同一 48 MB 文件、同一台 iPhone，A/B）：
 *
 *	 collect_us   聚合比	    速率
 *	 1500（运行值） 4.52 MSDU/聚合  2.40 MB/s
 *	 200		3.72 MSDU/聚合  2.16 MB/s
 *
 * 那 1.5 ms 不是白等，它是**换取更大聚合块的成本**：改小之后每个聚合少装一个包，
 * 每帧开销占比上升，速率反而降了 10%。**不要调小。**（同一时段传输中
 * `peer_map` 显示对端给了 15/16 个槽，所以瓶颈不在这里，见 Plan.md §3.3。）
 */
static unsigned int passthru_awdl_collect_us;
module_param(passthru_awdl_collect_us, uint, 0644);
static unsigned int passthru_awdl_nss = 1;
module_param(passthru_awdl_nss, uint, 0644);
/* Histogram of "how many subframes went out in one submission", indexed by
 * subframe count.  There is one more bucket than the ceiling because a
 * submission carries 1..OPAIRSHARE_AGG_HARD_MAX subframes and a single-subframe
 * frame is also worth counting.
 *
 * The size was a literal 6 while the ceiling was 5.  `nfol + 1` reaches the
 * ceiling, so raising the ceiling to 8 without growing this array would have
 * made every 7- and 8-subframe submission write 16 and 24 bytes past the end of
 * a .bss object -- straight into whatever the linker put next.  Bound the array
 * by the ceiling it is indexed with, not by a number that happens to match
 * today.
 */
/* Room for all OPAIRSHARE_AGG_HARD_MAX+1 buckets plus the tail fields.  At 8
 * buckets of 20-digit counters the worst case is ~290 bytes, so the previous
 * literal 256 would have silently dropped `deferrals`/`nss` off the end --
 * scnprintf() returns what it actually wrote, so the reader would just see a
 * short line rather than an error.  The sysfs show buffer is a whole page.
 */
#define OPAIRSHARE_TXPACK_STATS_MAX	512
static atomic64_t opairshare_bulk_packs[OPAIRSHARE_AGG_HARD_MAX + 1];
static atomic64_t opairshare_collect_deferrals = ATOMIC64_INIT(0);
static int opairshare_txpack_get(char *out, const struct kernel_param *kp)
{
    unsigned int i;
    int n = 0;
    (void)kp;
    n += scnprintf(out + n, OPAIRSHARE_TXPACK_STATS_MAX - n, "p1=%lld", (long long)atomic64_read(&opairshare_bulk_packs[1]));
    for (i = 2; i <= OPAIRSHARE_AGG_HARD_MAX; i++)
        n += scnprintf(out + n, OPAIRSHARE_TXPACK_STATS_MAX - n, " p%u=%lld", i,
            (long long)atomic64_read(&opairshare_bulk_packs[i]));
    n += scnprintf(out + n, OPAIRSHARE_TXPACK_STATS_MAX - n,
        " deferrals=%lld collect_us=%u nss=%u\n",
        (long long)atomic64_read(&opairshare_collect_deferrals),
        READ_ONCE(passthru_awdl_collect_us), READ_ONCE(passthru_awdl_nss));
    return n;
}
static const struct kernel_param_ops opairshare_txpack_ops = { .get = opairshare_txpack_get };
module_param_cb(opairshare_tx_pack_stats, &opairshare_txpack_ops, NULL, 0444);

static atomic64_t opairshare_agg_frames = ATOMIC64_INIT(0);
static atomic64_t opairshare_agg_msdus = ATOMIC64_INIT(0);
static atomic64_t opairshare_agg_bytes = ATOMIC64_INIT(0);
static atomic64_t opairshare_agg_wrapped = ATOMIC64_INIT(0);
static atomic64_t opairshare_agg_followers_dropped = ATOMIC64_INIT(0);
static atomic64_t opairshare_ackf_dropped = ATOMIC64_INIT(0);

static int opairshare_agg_stats_get(char *out, const struct kernel_param *kp)
{
	(void)kp;
	return scnprintf(out, 256,
		"aggregates=%lld msdus=%lld bytes=%lld wrapped=%lld followers_dropped=%lld ackf_dropped=%lld mode=%u max=%u cap=%u ackfilter=%u phy=%u mcs=%u\n",
		(long long)atomic64_read(&opairshare_agg_frames), (long long)atomic64_read(&opairshare_agg_msdus),
		(long long)atomic64_read(&opairshare_agg_bytes), (long long)atomic64_read(&opairshare_agg_wrapped),
		(long long)atomic64_read(&opairshare_agg_followers_dropped),
		(long long)atomic64_read(&opairshare_ackf_dropped), READ_ONCE(passthru_awdl_amsdu),
		READ_ONCE(passthru_awdl_amsdu_max), READ_ONCE(passthru_awdl_amsdu_bytes),
		(unsigned int)READ_ONCE(passthru_awdl_ackfilter), READ_ONCE(passthru_awdl_phy),
		READ_ONCE(passthru_awdl_mcs));
}
static const struct kernel_param_ops opairshare_agg_stats_ops = { .get = opairshare_agg_stats_get };
module_param_cb(opairshare_agg_stats, &opairshare_agg_stats_ops, NULL, 0444);

/* A follower or a filtered ACK never reaches the metric "register" step, so its
 * "processing" token (taken by opairshare_metric_dequeue) is returned here.  Unlike
 * opairshare_metric_drop() this does not count a worker drop.
 */
static void opairshare_metric_coalesced(struct opairshare_bridge_item *item)
{
	unsigned long flags;

	(void)item;
	spin_lock_irqsave(&opairshare_metric_lock, flags);
	opairshare_metric_dec(&opairshare_metric_processing);
	spin_unlock_irqrestore(&opairshare_metric_lock, flags);
}

/* Classify a frame at enqueue (skb still holds radiotap + 802.11 + MSDU). */
static void opairshare_agg_classify(struct opairshare_agg_meta *m, const struct sk_buff *skb,
							  uint16_t rtlen, const uint8_t *hdr26, unsigned int len)
{
	uint8_t peek[OPAIRSHARE_AGG_PEEK];
	unsigned int avail = len - OPAIRSHARE_AGG_QOS_HDR;
	unsigned int npk = min_t(unsigned int, avail, sizeof(peek));

	if (len < OPAIRSHARE_AGG_QOS_HDR ||
		skb_copy_bits(skb, rtlen + OPAIRSHARE_AGG_QOS_HDR, peek, npk)) {
		memset(m, 0, sizeof(*m));
		return;
	}
	opairshare_agg_parse(hdr26, peek, npk, avail, m);
}

/* Detach up to OPAIRSHARE_AGG_HARD_MAX-1 queued followers behind `lead`.  Stops at
 * the first frame that may not join so frame order to a peer is never changed.
 * Takes opairshare_bridge_lock; the caller holds no lock.
 */
static unsigned int opairshare_agg_gather(struct opairshare_bridge_item *lead,
									struct opairshare_bridge_item **fol)
{
	struct opairshare_bridge_item *it, *tmp;
	unsigned int max_n = min_t(unsigned int, READ_ONCE(passthru_awdl_amsdu_max),
							   OPAIRSHARE_AGG_HARD_MAX);
	uint32_t max_mpdu = READ_ONCE(passthru_awdl_amsdu_bytes);
	uint32_t body = OPAIRSHARE_AGG_SUB_HDR + lead->agg.msdu_len, nb;
	unsigned int n = 1, last = lead->agg.msdu_len;
	unsigned long flags;

	if (OPAIRSHARE_AGG_QOS_HDR + body > max_mpdu)
		return 0;
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	list_for_each_entry_safe(it, tmp, &opairshare_bridge_queue, list) {
		if (it->trace_id || it->vdev != lead->vdev || it->freq != lead->freq ||
			it->awdl_attempts != lead->awdl_attempts)
			break;
		nb = opairshare_agg_join(&lead->agg, &it->agg, n, body, last, max_n, max_mpdu);
		if (!nb)
			break;
		list_del(&it->list);
		opairshare_metric_dequeue(it);
		fol[n - 1] = it;
		body = nb;
		last = it->agg.msdu_len;
		n++;
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	return n - 1;
}

/* MPDU bytes (802.11 header included) of lead + nfol followers, 0 if invalid. */
static unsigned int opairshare_agg_total(struct opairshare_bridge_item *lead,
								   struct opairshare_bridge_item **fol, unsigned int nfol)
{
	uint16_t lens[OPAIRSHARE_AGG_HARD_MAX];
	uint32_t off[OPAIRSHARE_AGG_HARD_MAX], body;
	unsigned int i;

	lens[0] = lead->agg.msdu_len;
	for (i = 0; i < nfol; i++)
		lens[i + 1] = fol[i]->agg.msdu_len;
	body = opairshare_agg_layout(lens, nfol + 1, off);
	return body ? OPAIRSHARE_AGG_QOS_HDR + body : 0;
}

/* Build the aggregate in `data` (already sized by opairshare_agg_total).  0 = ok. */
static int opairshare_agg_build(uint8_t *data, struct opairshare_bridge_item *lead,
						  struct opairshare_bridge_item **fol, unsigned int nfol)
{
	struct opairshare_bridge_item *src[OPAIRSHARE_AGG_HARD_MAX];
	uint16_t lens[OPAIRSHARE_AGG_HARD_MAX];
	uint32_t off[OPAIRSHARE_AGG_HARD_MAX], body;
	unsigned int n = nfol + 1, i, j;

	src[0] = lead;
	lens[0] = lead->agg.msdu_len;
	for (i = 0; i < nfol; i++) {
		src[i + 1] = fol[i];
		lens[i + 1] = fol[i]->agg.msdu_len;
	}
	body = opairshare_agg_layout(lens, n, off);
	if (!body)
		return -EINVAL;
	if (skb_copy_bits(lead->skb, lead->radiotap_len, data, OPAIRSHARE_AGG_QOS_HDR))
		return -EFAULT;
	for (i = 0; i < n; i++) {
		uint8_t *p = data + OPAIRSHARE_AGG_QOS_HDR + off[i];
		const struct opairshare_agg_meta *m = &src[i]->agg;

		opairshare_agg_put_subhdr(p, m->ra, m->ta, m->msdu_len);
		if (skb_copy_bits(src[i]->skb, src[i]->radiotap_len + OPAIRSHARE_AGG_QOS_HDR,
						  p + OPAIRSHARE_AGG_SUB_HDR, m->msdu_len))
			return -EFAULT;
		if (i + 1 < n)
			for (j = 0; j < opairshare_agg_pad(m->msdu_len); j++)
				p[OPAIRSHARE_AGG_SUB_HDR + m->msdu_len + j] = 0;
	}
	data[24] |= 0x80;           /* QoS Control: A-MSDU Present */
	return 0;
}

/* Terminal for the followers: their bytes travel (or died) with the leader. */
static void opairshare_agg_settle(struct opairshare_bridge_item **fol, unsigned int n, bool sent)
{
	unsigned int i;

	for (i = 0; i < n; i++) {
		struct opairshare_bridge_item *f = fol[i];

		opairshare_metric_coalesced(f);
		if (sent) {
			consume_skb(f->skb);
		} else {
			atomic64_inc(&opairshare_bridge_dropped);
			atomic64_inc(&opairshare_agg_followers_dropped);
			dev_kfree_skb_any(f->skb);
		}
		wlan_objmgr_vdev_release_ref(f->vdev, WLAN_MGMT_NB_ID);
		kfree(f);
		opairshare_bridge_done();
	}
}

/* Remove, from the queue, the newest queued plain ACK that `nm` supersedes. */
static struct opairshare_bridge_item *opairshare_ackf_detach(struct wlan_objmgr_vdev *vdev,
												 const struct opairshare_agg_meta *nm)
{
	struct opairshare_bridge_item *it, *found = NULL;
	unsigned int scanned = 0;
	unsigned long flags;

	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (opairshare_bridge_accepting && opairshare_bridge_wq && vdev &&
		opairshare_bridge_id == wlan_vdev_get_id(vdev)) {
		list_for_each_entry_reverse(it, &opairshare_bridge_queue, list) {
			if (++scanned > 24)
				break;
			if (it->vdev == vdev && !it->trace_id &&
				opairshare_ackf_redundant(&it->agg, nm)) {
				found = it;
				break;
			}
		}
		if (found) {
			list_del(&found->list);
			opairshare_metric_dequeue(found);
		}
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	return found;
}

static void opairshare_ackf_settle(struct opairshare_bridge_item *v)
{
	opairshare_metric_coalesced(v);
	atomic64_inc(&opairshare_ackf_dropped);
	consume_skb(v->skb);
	wlan_objmgr_vdev_release_ref(v->vdev, WLAN_MGMT_NB_ID);
	kfree(v);
	opairshare_bridge_done();
}

/* Shared by the kernel experiment and host sanitizer tests. */
static inline unsigned long long
opairshare_collect_remaining(unsigned long long age_ns, unsigned int wait_us,
                       unsigned int have, unsigned int goal, int bulk,
                       int blocker, int accepting)
{
    unsigned long long limit;
    if (!accepting || !bulk || blocker || !wait_us || have >= goal)
        return 0;
    if (wait_us > 2000)
        wait_us = 2000;
    limit = (unsigned long long)wait_us * 1000;
    return age_ns >= limit ? 0 : limit - age_ns;
}

/* Called with bridge_lock held. The first packet's enqueue timestamp fixes
 * the deadline: incoming packets never extend it. No sleeping worker. */
static u64 opairshare_collect_delay_locked(struct opairshare_bridge_item *lead)
{
    struct opairshare_bridge_item *it;
    unsigned int have = 1, last = lead->agg.msdu_len;
    unsigned int goal = min_t(unsigned int, READ_ONCE(passthru_awdl_amsdu_max), OPAIRSHARE_AGG_HARD_MAX);
    u32 body = OPAIRSHARE_AGG_SUB_HDR + last, next;
    bool blocker = false;
    if (!READ_ONCE(passthru_awdl_collect_us) ||
        READ_ONCE(passthru_awdl_amsdu) != 2 || lead->trace_id ||
        READ_ONCE(passthru_awdl_retry) || !lead->agg.eligible || last < 1000)
        return 0;
    list_for_each_entry(it, &opairshare_bridge_queue, list) {
        if (it == lead)
            continue;
        if (it->trace_id || it->vdev != lead->vdev || it->freq != lead->freq ||
            it->awdl_attempts != lead->awdl_attempts) {
            blocker = true;
            break;
        }
        next = opairshare_agg_join(&lead->agg, &it->agg, have, body, last, goal,
                             READ_ONCE(passthru_awdl_amsdu_bytes));
        if (!next) {
            blocker = true;
            break;
        }
        body = next;
        last = it->agg.msdu_len;
        if (++have >= goal)
            break;
    }
    return opairshare_collect_remaining(ktime_get_ns() - lead->metric_enqueued,
        READ_ONCE(passthru_awdl_collect_us), have, goal, 1, blocker,
        opairshare_bridge_accepting);
}

static void opairshare_bridge_worker(struct work_struct *work)
{
	struct opairshare_bridge_item *item, *btmp;
	struct wlan_objmgr_peer *peer;
	struct wmi_mgmt_params mgmt;
	tp_wma_handle wma;
	void *dp_soc;
	qdf_nbuf_t buf;
	uint8_t *data;
	unsigned long flags;
	unsigned int len;
	uint8_t id;
	QDF_STATUS status;
	bool accepting, pack_bulk, retry_tracked = false, bh_off = false;
	u64 collect_delay;
	struct opairshare_bridge_item *fol[OPAIRSHARE_AGG_HARD_MAX];
	unsigned int nfol = 0;
	LIST_HEAD(batch);

	/* No RTNL or osif transaction lock: stop drains us while holding them. */
	if (atomic_cmpxchg(&opairshare_tdls_prune_req, 1, 0) == 1) {
		wma = cds_get_context(QDF_MODULE_ID_WMA);
		id = READ_ONCE(opairshare_target_id);
		if (wma && id != WLAN_INVALID_VDEV_ID)
			opairshare_target_prune_stale_tdls(wma, id);
	}
	if (atomic_cmpxchg(&opairshare_ba_rebuild_req, 1, 0) == 1) {
		wma = cds_get_context(QDF_MODULE_ID_WMA);
		id = READ_ONCE(opairshare_target_id);
		if (wma && id != WLAN_INVALID_VDEV_ID)
			opairshare_target_rebuild_wedged_peer(wma, id);
	}
	for (;;) {
		unsigned int batch_n = 0;
		bool batch_ok = (READ_ONCE(passthru_awdl_collect_us) == 0 &&
				 READ_ONCE(passthru_awdl_dp_tx) == 2 &&
				 READ_ONCE(passthru_tx_encap) == htt_cmn_pkt_type_native_wifi);

		spin_lock_irqsave(&opairshare_bridge_lock, flags);
		if (list_empty(&opairshare_bridge_queue)) {
			spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
			if (bh_off) {
				local_bh_enable();
				bh_off = false;
			}
			return;
		}
		accepting = opairshare_bridge_accepting;
		if (batch_ok) {
			while (!list_empty(&opairshare_bridge_queue) && batch_n < 64) {
				item = list_first_entry(&opairshare_bridge_queue,
							struct opairshare_bridge_item, list);
				list_move_tail(&item->list, &batch);
				opairshare_metric_dequeue(item);
				if (item->trace_id)
					item->trace_dequeued = ktime_get_ns();
				batch_n++;
			}
		} else {
			item = list_first_entry(&opairshare_bridge_queue,
						struct opairshare_bridge_item, list);
			collect_delay = opairshare_collect_delay_locked(item);
			if (collect_delay) {
				atomic64_inc(&opairshare_collect_deferrals);
				hrtimer_start(&opairshare_collect_timer,
					      ns_to_ktime(collect_delay), HRTIMER_MODE_REL);
				spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
				if (bh_off) {
					local_bh_enable();
					bh_off = false;
				}
				return;
			}
			list_move_tail(&item->list, &batch);
			opairshare_metric_dequeue(item);
			if (item->trace_id)
				item->trace_dequeued = ktime_get_ns();
		}
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);

		wma = cds_get_context(QDF_MODULE_ID_WMA);
		dp_soc = cds_get_context(QDF_MODULE_ID_SOC);

		list_for_each_entry_safe(item, btmp, &batch, list) {
			list_del(&item->list);
			pack_bulk = item->agg.eligible && item->agg.msdu_len >= 1000;
			retry_tracked = false;
			id = wlan_vdev_get_id(item->vdev);
			if (!accepting || !wma || id >= wma->max_bssid ||
			    wma->interfaces[id].vdev != item->vdev ||
			    !opairshare_pas_fwtype_ok(wma->interfaces[id].type) ||
			    cds_is_driver_recovering() ||
			    !wmi_service_enabled(wma->wmi_handle, wmi_service_mgmt_tx_wmi))
				goto drop;
			/* stage54: in mode 2 the head frame carries the frames already queued
			 * behind it (same peer/TID) as further A-MSDU subframes.
			 */
			nfol = 0;
			if (READ_ONCE(passthru_awdl_amsdu) == 2 && item->agg.eligible &&
				!item->trace_id && !READ_ONCE(passthru_awdl_retry) &&
				!(READ_ONCE(passthru_tx_encap) == htt_cmn_pkt_type_native_wifi &&
				  READ_ONCE(passthru_awdl_dp_tx)))
				nfol = opairshare_agg_gather(item, fol);
			len = item->skb->len - item->radiotap_len;
			if (nfol) {
				len = opairshare_agg_total(item, fol, nfol);
				if (!len)
					goto drop;
			} else if (READ_ONCE(passthru_awdl_dp_tx) == 2 &&
				   READ_ONCE(passthru_tx_encap) == htt_cmn_pkt_type_native_wifi &&
				   len >= 26) {
				/* Fast path for steady-state NATIVE_WIFI DP TX: reuse item->skb
				 * in-place (zero alloc, zero memcpy) whenever linear & unshared.
				 */
				uint8_t hdr26[26];

				if (!skb_copy_bits(item->skb, item->radiotap_len, hdr26, sizeof(hdr26)) &&
				    hdr26[0] == 0x88 && hdr26[1] == 0 && !(hdr26[4] & 1)) {
					bool dp_ready = opairshare_awdl_target_dp_ready(id, hdr26 + 4);

					if (unlikely(!dp_ready)) {
						if (bh_off) {
							local_bh_enable();
							bh_off = false;
						}
						opairshare_target_learn(wma, item, id, hdr26 + 4);
						if (opairshare_target_ensure(wma, item->vdev, id, hdr26 + 4))
							goto drop;
						dp_ready = opairshare_awdl_target_dp_ready(id, hdr26 + 4);
						if (!dp_ready)
							opairshare_awdl_target_touch(id, hdr26 + 4);
					}
					if (dp_ready) {
						extern qdf_nbuf_t dp_tx_send_passthru(
							struct cdp_soc_t *soc_hdl, uint8_t vdev_id,
							qdf_nbuf_t nbuf);
						struct sk_buff *skb = item->skb;
						qdf_nbuf_t dp_skb;

						if (!dp_soc)
							goto drop;
						if (likely(!skb_is_nonlinear(skb) && !skb_shared(skb) &&
							   !skb_cloned(skb) && item->radiotap_len >= 8 &&
							   skb->len >= item->radiotap_len + 26)) {
							uint8_t *mac = skb->data + item->radiotap_len;

							if (item->sequence_valid)
								opairshare_awdl_sequence_apply(mac, item->sequence_control);
							if (READ_ONCE(passthru_awdl_tid) >= 0) {
								int t = READ_ONCE(passthru_awdl_tid);

								if (t == 100)
									t = atomic_inc_return(&opairshare_awdl_tid_rr) & 7;
								mac[24] = (mac[24] & 0xf0) | (t & 0xf);
							}
							if (READ_ONCE(passthru_awdl_ack_policy))
								mac[24] = (mac[24] & 0x9f) |
									((READ_ONCE(passthru_awdl_ack_policy) & 0x3) << 5);
							skb_orphan(skb);
							memset(skb->cb, 0, sizeof(skb->cb));
							item->skb = NULL;
							if (!bh_off) {
								local_bh_disable();
								bh_off = true;
							}
							dp_skb = dp_tx_send_passthru(dp_soc, id, skb);
							if (dp_skb) {
								item->skb = dp_skb;
								goto drop;
							}
						} else {
							static const uint8_t min_rt[8] = {0, 0, 8, 0, 0, 0, 0, 0};
							uint8_t *dst;

							dp_skb = qdf_nbuf_alloc(NULL, len + 8, 64, 4, false);
							if (!dp_skb)
								goto drop;
							dst = qdf_nbuf_put_tail(dp_skb, len + 8);
							if (!dst) {
								qdf_nbuf_free(dp_skb);
								goto drop;
							}
							memcpy(dst, min_rt, 8);
							if (skb_copy_bits(skb, item->radiotap_len, dst + 8, len)) {
								qdf_nbuf_free(dp_skb);
								goto drop;
							}
							if (item->sequence_valid)
								opairshare_awdl_sequence_apply(dst + 8, item->sequence_control);
							if (READ_ONCE(passthru_awdl_tid) >= 0) {
								int t = READ_ONCE(passthru_awdl_tid);

								if (t == 100)
									t = atomic_inc_return(&opairshare_awdl_tid_rr) & 7;
								dst[8 + 24] = (dst[8 + 24] & 0xf0) | (t & 0xf);
							}
							if (READ_ONCE(passthru_awdl_ack_policy))
								dst[8 + 24] = (dst[8 + 24] & 0x9f) |
									((READ_ONCE(passthru_awdl_ack_policy) & 0x3) << 5);
							if (!bh_off) {
								local_bh_disable();
								bh_off = true;
							}
							dp_skb = dp_tx_send_passthru(dp_soc, id, dp_skb);
							if (dp_skb) {
								qdf_nbuf_free(dp_skb);
								goto drop;
							}
							consume_skb(skb);
							item->skb = NULL;
						}
						opairshare_metric_coalesced(item);
						if (item->trace_id)
							opairshare_trace_pre_drop(item);
						if (pack_bulk)
							atomic64_inc(&opairshare_bulk_packs[1]);
						wlan_objmgr_vdev_release_ref(item->vdev, WLAN_MGMT_NB_ID);
						kfree(item);
						opairshare_bridge_done();
						continue;
					}
				}
			}
			if (bh_off) {
				local_bh_enable();
				bh_off = false;
			}
		status = cds_packet_alloc(len + OPAIRSHARE_AMSDU_OVERHEAD(OPAIRSHARE_AMSDU_MAX_SUBFRAMES),
			(void **)&data, (void **)&buf);
		if (QDF_IS_STATUS_ERROR(status))
			goto drop;
		if (nfol ? opairshare_agg_build(data, item, fol, nfol) :
		    skb_copy_bits(item->skb, item->radiotap_len, data, len)) {
			cds_packet_free(buf);
			goto drop;
		}
		/* Assignment is snapshotted at enqueue. A later parameter write
		 * cannot alter ownership of an already accepted item. Only the
		 * copied MAC header changes; native AWDL/IPv6/TCP bytes stay intact.
		 */
		if (item->sequence_valid)
			opairshare_awdl_sequence_apply(data, item->sequence_control);
		/* Diagnostic ACK-policy rewrite; 0 leaves the frame byte-identical. */
		if (data[0] == 0x88 && data[1] == 0 &&
		    READ_ONCE(passthru_awdl_tid) >= 0) {
			int t = READ_ONCE(passthru_awdl_tid);

			if (t == 100)
				t = atomic_inc_return(&opairshare_awdl_tid_rr) & 7;
			data[24] = (data[24] & 0xf0) | (t & 0xf);
		}
		/* Wrap the payload as a single-subframe A-MSDU.
		 *
		 * On the wire, relative to the 26-octet QoS data MAC header:
		 *   +26 DA(6)   = addr1 (RA)
		 *   +32 SA(6)   = addr2 (TA)
		 *   +38 Length(2), MSDU length, MOST SIGNIFICANT OCTET FIRST
		 *   +40 MSDU    = the original payload, AWDL LLC included
		 * A single-subframe A-MSDU has no following subframe, so no
		 * alignment padding is appended: the last subframe is never
		 * padded. The only growth is the 14-octet subframe header, which
		 * cds_packet_alloc() reserved above.
		 *
		 * Evidence: stage53-amsdu/AM-SDU-FINDINGS.md. The layout comes from
		 * the standard; three decodable A-MSDU frames from OTHER Apple AWDL
		 * devices on channel 149 (not this link) agree with it and with no
		 * other reading. The previous code wrote the Length little-endian
		 * and padded the MSDU instead of the subframe, and the peer ACKed
		 * and dropped every frame it produced.
		 */
		if (data[0] == 0x88 && data[1] == 0 &&
		    !nfol && READ_ONCE(passthru_awdl_amsdu) == 1 && len > 26 &&
		    !(READ_ONCE(passthru_tx_encap) == htt_cmn_pkt_type_native_wifi &&
		      READ_ONCE(passthru_awdl_dp_tx))) {
			uint16_t plen = len - 26;

			if (plen <= OPAIRSHARE_AMSDU_MAX_MSDU &&
			    len + OPAIRSHARE_AMSDU_SUBFRAME_HDR <= READ_ONCE(passthru_awdl_amsdu_bytes)) {
				atomic64_inc(&opairshare_agg_wrapped);
				memmove(data + 26 + OPAIRSHARE_AMSDU_SUBFRAME_HDR,
					data + 26, plen);
				memmove(data + 26, data + 4, 6);   /* DA = addr1 */
				memmove(data + 32, data + 10, 6);  /* SA = addr2 */
				data[38] = (uint8_t)(plen >> 8);   /* Length, MSB first */
				data[39] = (uint8_t)(plen & 0xff);
				data[24] |= 0x80;   /* QoS Control: A-MSDU Present */
				len += OPAIRSHARE_AMSDU_SUBFRAME_HDR;
			}
		}
		if (data[0] == 0x88 && data[1] == 0 &&
		    READ_ONCE(passthru_awdl_ack_policy))
			data[24] = (data[24] & 0x9f) |
				((READ_ONCE(passthru_awdl_ack_policy) & 0x3) << 5);
		/* Worker owns item/vdev references; Stop flushes this worker
		 * before deleting any diagnostic target or the native vdev.
		 */
		if (data[0] == 0x88 && data[1] == 0)
			opairshare_target_learn(wma, item, id, data + 4);
		if (data[0] == 0x88 && data[1] == 0 &&
		    opairshare_target_ensure(wma, item->vdev, id, data + 4)) {
			cds_packet_free(buf);
			goto drop;
		}
		if (READ_ONCE(passthru_awdl_dp_tx) == 2 &&
		    data[0] == 0x88 && data[1] == 0 && !(data[4] & 1) &&
		    opairshare_awdl_target_dp_ready(id, data + 4)) {
			extern qdf_nbuf_t dp_tx_send_passthru(
				struct cdp_soc_t *soc_hdl, uint8_t vdev_id,
				qdf_nbuf_t nbuf);
			static const uint8_t min_rt[8] = {0, 0, 8, 0, 0, 0, 0, 0};
			void *dp_soc = cds_get_context(QDF_MODULE_ID_SOC);
			qdf_nbuf_t dp_skb = dp_soc ?
				qdf_nbuf_alloc(NULL, len + 8, 64, 4, false) : NULL;
			uint8_t *dst;

			if (!dp_skb) {
				cds_packet_free(buf);
				goto drop;
			}
			dst = qdf_nbuf_put_tail(dp_skb, len + 8);
			if (!dst) {
				qdf_nbuf_free(dp_skb);
				cds_packet_free(buf);
				goto drop;
			}
			memcpy(dst, min_rt, 8);
			memcpy(dst + 8, data, len);
			cds_packet_free(buf);
			local_bh_disable();
			dp_skb = dp_tx_send_passthru(dp_soc, id, dp_skb);
			local_bh_enable();
			if (dp_skb) {
				qdf_nbuf_free(dp_skb);
				goto drop;
			}
			opairshare_metric_coalesced(item);
			if (item->trace_id)
				opairshare_trace_pre_drop(item);
			if (pack_bulk) {
				atomic64_inc(&opairshare_bulk_packs[min_t(unsigned int, nfol + 1,
									 OPAIRSHARE_AGG_HARD_MAX)]);
			}
			if (nfol) {
				atomic64_inc(&opairshare_agg_frames);
				atomic64_add(nfol + 1, &opairshare_agg_msdus);
				atomic64_add(len, &opairshare_agg_bytes);
				opairshare_agg_settle(fol, nfol, true);
				nfol = 0;
			}
			consume_skb(item->skb);
			wlan_objmgr_vdev_release_ref(item->vdev, WLAN_MGMT_NB_ID);
			kfree(item);
			opairshare_bridge_done();
			continue;
		}
		if (data[0] == 0x88 && data[1] == 0 && !(data[4] & 1)) {
			opairshare_awdl_target_touch(id, data + 4);
			/* Prevent pre-assoc unicast QoS Data from entering
			 * WMI_MGMT_TX where firmware stalls it 1.50s (status=1)
			 * and head-of-line blocks ADDBA Responses queued behind
			 * it. Peer learning & target_ensure already ran above.
			 */
			if (READ_ONCE(passthru_bridge_drop_preassoc_data) &&
			    READ_ONCE(passthru_awdl_dp_tx)) {
				cds_packet_free(buf);
				goto drop;
			}
		}
		/* Pin the self peer of this PAS instance, rather than letting a
		 * global destination lookup select a peer on another STA vdev.
		 */
		peer = wlan_objmgr_get_peer(wma->psoc,
			wlan_objmgr_pdev_get_pdev_id(wma->pdev),
			wlan_vdev_mlme_get_macaddr(item->vdev), WLAN_MGMT_NB_ID);
		if (!peer || wlan_peer_get_vdev(peer) != item->vdev) {
			if (peer)
				wlan_objmgr_peer_release_ref(peer, WLAN_MGMT_NB_ID);
			cds_packet_free(buf);
			goto drop;
		}
		qdf_mem_zero(&mgmt, sizeof(mgmt));
		mgmt.tx_frame = buf;
		mgmt.frm_len = len;
		mgmt.vdev_id = id;
		mgmt.pdata = data;
		mgmt.chanfreq = READ_ONCE(passthru_mgmt_home_channel) ? 0 :
			((data[0] == 0xd0 || (data[0] == 0x88 && (data[4] & 1))) ?
			 item->freq : 0);
		if (READ_ONCE(passthru_mgmt_raw_tx) ||
		    (data[0] == 0x88 && data[1] == 0 &&
		     READ_ONCE(passthru_awdl_wmi_raw))) {
			/* FW ABI: explicit RAW params select the non-pause TID.
			 * Frames here are already complete 802.11 management frames.
			 * Use the original WMA rate encoder, not custom bit values.
			 */
			mgmt.tx_params_valid = true;
			wma_update_tx_send_params(&mgmt.tx_param, RATEID_6MBPS);
			if (data[0] == 0x88 && data[1] == 0 &&
			    READ_ONCE(passthru_awdl_wmi_raw)) {
				/* The rate helper initializes MGMT. The firmware ABI
				 * requires DATA=1 for this complete AWDL data frame.
				 * Multicast/broadcast frames (addr1 bit 0 set) never
				 * receive an 802.11 ACK: send once at 20 MHz basic rate
				 * so they cannot head-of-line block WMI_MGMT_TX (and
				 * ADDBA Responses queued behind them) for 1.5s.
				 */
				bool mcast = !!(data[4] & 1);

				wma_update_tx_send_params(&mgmt.tx_param,
					mcast ? RATEID_6MBPS : opairshare_awdl_rate_id());
				mgmt.tx_param.frame_type = WMA_TX_SEND_DATA_TYPE;
				mgmt.tx_param.retry_limit = mcast ? 1 : item->awdl_attempts;
				mgmt.tx_param.bw_mask =
					(!mcast && opairshare_passthru_want_wide()) ?
					BIT(4) : BIT(2); /* 80 MHz : 20 MHz */
				if (!mcast && READ_ONCE(passthru_awdl_phy)) {
					mgmt.tx_param.preamble_type = BIT(READ_ONCE(passthru_awdl_phy));
					mgmt.tx_param.mcs_mask = BIT(READ_ONCE(passthru_awdl_mcs));
					mgmt.tx_param.nss_mask = BIT(READ_ONCE(passthru_awdl_nss) == 2 ? 1 : 0);
				}
			}
		}
		mgmt.qdf_ctx = cds_get_context(QDF_MODULE_ID_QDF_DEVICE);
		mgmt.use_6mbps = item->freq > 3000;
		mgmt.tx_type = GENERIC_NODOWLOAD_ACK_COMP_INDEX;
		pr_info_ratelimited("OPAIRSHAREBRIDGESEND: vdev=%u freq=%u fc=%02x%02x len=%u\n",
			id, item->freq, data[1], data[0], len);
		/* Same native mgmt_txrx/WMI path as wma_tx_packet. The framework
		 * retains peer/descriptor on success. On failure we retain buf.
		 */
		opairshare_trace_register(item, buf, data, len, wma->pdev, id);
		opairshare_metric_register(item, buf, wma->pdev, id);
		/* Register ownership before the submit: the callback only receives
		 * buf, and the pointer must resolve from the moment the firmware can
		 * complete. A registration failure is settled here, before the
		 * submit, so there is exactly one terminal per item.
		 */
		if (READ_ONCE(passthru_awdl_retry)) {
			spin_lock_irqsave(&opairshare_bridge_lock, flags);
			retry_tracked = opairshare_bridge_inflight_add_locked(item, buf);
			if (retry_tracked && !item->first_submit_ns)
				item->first_submit_ns = ktime_get_ns();
			spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
			if (!retry_tracked) {
				opairshare_metric_remove(buf, true, 0);
				opairshare_trace_remove(buf, true, 0);
				item->trace_id = 0;
				pr_info_ratelimited("OPAIRSHAREBRIDGERETRY: inflight full\n");
				cds_packet_free(buf);
				goto drop;
			}
		}
		status = wlan_mgmt_txrx_mgmt_frame_tx(peer, wma->mac_context, buf,
			NULL, opairshare_bridge_complete, WLAN_UMAC_COMP_MLME, &mgmt);
		wlan_objmgr_peer_release_ref(peer, WLAN_MGMT_NB_ID);
		if (QDF_IS_STATUS_ERROR(status) && retry_tracked) {
			bool ours;
			spin_lock_irqsave(&opairshare_bridge_lock, flags);
			ours = opairshare_bridge_inflight_drop_locked(item);
			spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
			if (!ours) {
				/* The framework ran the completion on its own failure path and
				 * already settled this item: it owns buf and the terminal.
				 * Never free buf or settle pending a second time here.
				 */
				opairshare_metric_return(item);
				pr_err_ratelimited("OPAIRSHAREBRIDGERETRY: submit rc=%d settled by completion\n",
						   status);
				continue;
			}
		}
		opairshare_metric_return(item);
		if (QDF_IS_STATUS_ERROR(status)) {
			opairshare_metric_remove(buf, true, status);
			opairshare_trace_remove(buf, true, status);
			item->trace_id = 0;
			pr_info_ratelimited("OPAIRSHAREBRIDGEFAIL: native status=%d\n", status);
			cds_packet_free(buf);
			goto drop;
		}
		atomic64_inc(&opairshare_bridge_submitted);
		/* Bracket, don't rely on indentation: this translation unit is built
		 * with -Werror and clang's -Wmisleading-indentation fires when the
		 * body of a single-statement `if` sits at a different tab stop.
		 */
		if (pack_bulk) {
			atomic64_inc(&opairshare_bulk_packs[min_t(unsigned int, nfol + 1,
								 OPAIRSHARE_AGG_HARD_MAX)]);
		}
		if (nfol) {
			atomic64_inc(&opairshare_agg_frames);
			atomic64_add(nfol + 1, &opairshare_agg_msdus);
			atomic64_add(len, &opairshare_agg_bytes);
			opairshare_agg_settle(fol, nfol, true);
			nfol = 0;
		}
		if (!retry_tracked) {
			consume_skb(item->skb);
			wlan_objmgr_vdev_release_ref(item->vdev, WLAN_MGMT_NB_ID);
			kfree(item);
		}
		continue;
drop:
			if (bh_off) {
				local_bh_enable();
				bh_off = false;
			}
			opairshare_agg_settle(fol, nfol, false);
			nfol = 0;
			opairshare_metric_drop(item);
			opairshare_trace_pre_drop(item);
			atomic64_inc(&opairshare_bridge_dropped);
			if (item->skb)
				dev_kfree_skb_any(item->skb);
			wlan_objmgr_vdev_release_ref(item->vdev, WLAN_MGMT_NB_ID);
			kfree(item);
			opairshare_bridge_done();
		}
		if (bh_off) {
			local_bh_enable();
			bh_off = false;
		}
	}
}

/* true means skb consumed; false preserves the original data/control path. */
/* 0=fallback unchanged, 1=consumed, 2=BUSY with the skb untouched. */
int opairshare_pas_mgmt_xmit(struct sk_buff *skb, struct wlan_objmgr_vdev *vdev, struct net_device *dev)
{
	struct opairshare_bridge_item *item;
	uint8_t rt[8], fcbytes[2], source[6], seqhdr[26];
	bool sequence_requested = false, trace_eligible = false;
	int accept_failure = 0;
	uint16_t rtlen, fc;
	unsigned int len;
	unsigned long flags;
	struct opairshare_agg_meta nm;
	struct opairshare_bridge_item *victim;
	bool have_hdr = false;
	if (!passthru_mgmt_bridge)
		return false;
	if (skb_copy_bits(skb, 0, rt, sizeof(rt)))
		goto invalid;
	rtlen = rt[2] | (rt[3] << 8);
	if (rt[0] || rtlen < 8 || rtlen > skb->len ||
	    skb_copy_bits(skb, rtlen, fcbytes, sizeof(fcbytes)))
		goto invalid;
	fc = fcbytes[0] | (fcbytes[1] << 8);
	if ((fc & IEEE80211_FCTL_FTYPE) != IEEE80211_FTYPE_MGMT) {
		uint8_t llc[8];
		static const uint8_t awdl_llc[8] =
			{0xaa, 0xaa, 0x03, 0x00, 0x17, 0xf2, 0x08, 0x00};
		/* Only ordinary no-DS, unprotected QoS AWDL data. Other data
		 * stays on the original TCL path; no packet header is changed.
		 */
		if (!READ_ONCE(passthru_awdl_wmi_raw) || fc != 0x0088 ||
		    skb->len - rtlen < 42 ||
		    skb_copy_bits(skb, rtlen + 26, llc, sizeof(llc)) ||
		    qdf_mem_cmp(llc, awdl_llc, sizeof(llc)))
			return false;
	}
	len = skb->len - rtlen;
	/* Initial supported set avoids native probe-response TSF rewriting.
	 * Arbitrary probe-request/action contents are copied without templates.
	 */
	if (len < 24 || len > 2304 ||
	    (fc != IEEE80211_STYPE_PROBE_REQ && fc != IEEE80211_STYPE_ACTION &&
	     fc != 0x0088) ||
	    (fc == IEEE80211_STYPE_ACTION && len < 25))
		goto invalid;
	if (fc == 0x0088 && !skb_copy_bits(skb, rtlen, seqhdr, sizeof(seqhdr))) {
		sequence_requested = READ_ONCE(passthru_awdl_host_seq) &&
			opairshare_awdl_sequence_scope(rt, fc, seqhdr);
		trace_eligible = !(seqhdr[4] & 1);
		have_hdr = true;
		/* Opt-in hardware DP TX (TCL/TQM A-MPDU): hand unicast QoS
		 * AWDL data frames for an already-mapped remote peer directly
		 * back to hdd_hard_start_xmit_passthru -> ucfg_dp_start_xmit
		 * -> dp_start_xmit_passthru (zero alloc, zero kworker hop,
		 * updates dp_intf->stats for PCIe/DDR bus voting & PM QoS).
		 * Management frames, multicast, and initial peer-learning
		 * frames stay on the WMI bridge.
		 */
		if (READ_ONCE(passthru_awdl_dp_tx) && trace_eligible && vdev &&
		    !sequence_requested &&
		    (READ_ONCE(passthru_awdl_dp_tx) == 1 ||
		     (READ_ONCE(passthru_awdl_dp_tx) == 2 &&
		      READ_ONCE(passthru_tx_encap) == htt_cmn_pkt_type_native_wifi &&
		      !READ_ONCE(passthru_awdl_collect_us) &&
		      !READ_ONCE(opairshare_trace_budget))) &&
		    opairshare_awdl_target_dp_ready(wlan_vdev_get_id(vdev),
						    seqhdr + 4)) {
			int t = READ_ONCE(passthru_awdl_tid);
			unsigned int ap = READ_ONCE(passthru_awdl_ack_policy);

			if (t < 0 && !ap)
				return false;
			if (!skb_cloned(skb) && !skb_shared(skb) &&
			    skb_headlen(skb) >= rtlen + 26) {
				uint8_t *mac = skb->data + rtlen;

				if (t >= 0) {
					if (t == 100)
						t = atomic_inc_return(&opairshare_awdl_tid_rr) & 7;
					mac[24] = (mac[24] & 0xf0) | (t & 0xf);
				}
				if (ap)
					mac[24] = (mac[24] & 0x9f) | ((ap & 0x3) << 5);
				return false;
			}
		}
	}
	memset(&nm, 0, sizeof(nm));
	if (have_hdr && (READ_ONCE(passthru_awdl_amsdu) || READ_ONCE(passthru_awdl_ackfilter)))
		opairshare_agg_classify(&nm, skb, rtlen, seqhdr, len);
	/* A plain ACK that a queued older ACK of the same flow is superseded by
	 * frees its queue slot before the capacity checks below look at it.
	 */
	if (nm.ack_pure && READ_ONCE(passthru_awdl_ackfilter)) {
		victim = opairshare_ackf_detach(vdev, &nm);
		if (victim)
			opairshare_ackf_settle(victim);
	}
	/* A full queue needs no allocation or extra object reference to retry. */
	if (passthru_awdl_backpressure) {
		spin_lock_irqsave(&opairshare_bridge_lock, flags);
		if (vdev && dev && opairshare_bridge_accepting && opairshare_bridge_wq && opairshare_flow_dev == dev &&
		    opairshare_bridge_id == wlan_vdev_get_id(vdev) &&
		    atomic64_read(&opairshare_bridge_pending) >= READ_ONCE(passthru_awdl_capacity) && opairshare_flow_stop_locked()) {
			opairshare_flow_busy++;
			spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
			return 2;
		}
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	}
	item = kzalloc(sizeof(*item), GFP_ATOMIC);
	if (!item)
		goto invalid;
	if (!vdev || QDF_IS_STATUS_ERROR(wlan_objmgr_vdev_try_get_ref(vdev, WLAN_MGMT_NB_ID))) {
		kfree(item);
		goto invalid;
	}
	if (skb_copy_bits(skb, rtlen + 10, source, sizeof(source)) ||
	    qdf_mem_cmp(source, wlan_vdev_mlme_get_macaddr(vdev), sizeof(source))) {
		wlan_objmgr_vdev_release_ref(vdev, WLAN_MGMT_NB_ID);
		kfree(item);
		goto invalid;
	}
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (!opairshare_bridge_accepting || !opairshare_bridge_wq ||
	    opairshare_bridge_id != wlan_vdev_get_id(vdev))
		accept_failure = 1;
	else if (atomic64_read(&opairshare_bridge_pending) >= READ_ONCE(passthru_awdl_capacity)) {
		if (passthru_awdl_backpressure && opairshare_flow_dev == dev &&
		    opairshare_flow_stop_locked()) {
			opairshare_flow_busy++;
			spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
			wlan_objmgr_vdev_release_ref(vdev, WLAN_MGMT_NB_ID);
			kfree(item);
			return 2;
		}
		accept_failure = 2;
		if (trace_eligible) opairshare_trace_full_drop();
	} else if (!try_module_get(THIS_MODULE))
		accept_failure = 3;
	if (accept_failure) {
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		wlan_objmgr_vdev_release_ref(vdev, WLAN_MGMT_NB_ID);
		kfree(item);
		goto invalid;
	}
	if (opairshare_flow_bind_locked(dev)) {
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		module_put(THIS_MODULE);
		wlan_objmgr_vdev_release_ref(vdev, WLAN_MGMT_NB_ID);
		kfree(item);
		goto invalid;
	}
	item->skb = skb;
	item->agg = nm;
	item->vdev = vdev;
	item->radiotap_len = rtlen;
	item->freq = opairshare_bridge_freq;
	item->awdl_attempts = opairshare_awdl_attempts_snapshot(trace_eligible);
	opairshare_trace_accept(item, trace_eligible);
	item->sequence_valid = sequence_requested;
	if (sequence_requested)
		item->sequence_control = opairshare_awdl_sequence_allocate(seqhdr + 4,
									   seqhdr[24] & 15);
	atomic64_inc(&opairshare_bridge_pending);
	if (passthru_awdl_backpressure && atomic64_read(&opairshare_bridge_pending) >= READ_ONCE(passthru_awdl_capacity))
		opairshare_flow_stop_locked();
	atomic64_inc(&opairshare_bridge_accepted);
	opairshare_metric_accept(item, trace_eligible);
	list_add_tail(&item->list, &opairshare_bridge_queue);
	queue_work(opairshare_bridge_wq, &opairshare_bridge_work);
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	return true;
invalid:
	opairshare_metric_reject(accept_failure);
	atomic64_inc(&opairshare_bridge_dropped);
	dev_kfree_skb_any(skb);
	return true;
}

int opairshare_pas_mgmt_start(struct wlan_objmgr_vdev *vdev, uint16_t freq)
{
	struct workqueue_struct *wq, *ba_wq;
	tp_wma_handle wma;
	uint8_t id;
	unsigned long flags;
	int target_rc;
	if (!passthru_mgmt_bridge)
		return 0;
	wma = cds_get_context(QDF_MODULE_ID_WMA);
	id = wlan_vdev_get_id(vdev);
	if (!wma || id >= wma->max_bssid || !opairshare_pas_fwtype_ok(wma->interfaces[id].type) ||
	    wlan_vdev_mlme_get_opmode(vdev) != QDF_PASSTHRU_MODE ||
	    !wmi_service_enabled(wma->wmi_handle, wmi_service_mgmt_tx_wmi))
		return -EOPNOTSUPP;
	mutex_lock(&opairshare_bridge_lifecycle);
	wq = alloc_ordered_workqueue("opairshare_pas_mgmt", WQ_HIGHPRI);
	if (!wq) {
		mutex_unlock(&opairshare_bridge_lifecycle);
		return -ENOMEM;
	}
	ba_wq = alloc_ordered_workqueue("opairshare_ba", WQ_HIGHPRI | WQ_UNBOUND);
	if (!ba_wq) {
		destroy_workqueue(wq);
		mutex_unlock(&opairshare_bridge_lifecycle);
		return -ENOMEM;
	}
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (opairshare_bridge_wq || atomic64_read(&opairshare_bridge_pending) || opairshare_flow_dev) {
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		destroy_workqueue(ba_wq);
		destroy_workqueue(wq);
		mutex_unlock(&opairshare_bridge_lifecycle);
		return -EBUSY;
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	opairshare_pas_rx_order_end(NULL);
	target_rc = opairshare_target_prepare(wma, vdev, id);
	if (target_rc) {
		destroy_workqueue(ba_wq);
		destroy_workqueue(wq);
		mutex_unlock(&opairshare_bridge_lifecycle);
		return target_rc;
	}
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	hrtimer_init(&opairshare_collect_timer, CLOCK_MONOTONIC, HRTIMER_MODE_REL);
	opairshare_collect_timer.function = opairshare_collect_expire;
	/* Lifecycle+spin locks held; the prior instance has no pending
	 * frames. Pause/resume and channel changes never reset the counter.
	 */
	opairshare_awdl_sequence_reset();
	opairshare_trace_new_instance();
	opairshare_channel_reset();
	opairshare_bridge_wq = wq;
	opairshare_ba_wq = ba_wq;
	opairshare_bridge_id = id;
	opairshare_bridge_freq = freq;
	opairshare_bridge_accepting = true;
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	pr_info("OPAIRSHAREBRIDGESTART: vdev=%u freq=%u\n", id, freq);
	mutex_unlock(&opairshare_bridge_lifecycle);
	if (!READ_ONCE(passthru_coex_modem_active)) {
		unsigned int idle_q = READ_ONCE(passthru_mcc_idle_quota);

		if (idle_q >= 20 && idle_q <= 50)
			opairshare_mcc_quota_apply(idle_q);
	}
	return 0;
}

static int opairshare_bridge_pause_locked(uint8_t id)
{
	struct workqueue_struct *wq, *ba_wq;
	unsigned long flags;
	if (!passthru_mgmt_bridge)
		return 0;
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (id != opairshare_bridge_id || !opairshare_bridge_wq) {
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		return 0;
	}
	opairshare_bridge_accepting = false;
	wq = opairshare_bridge_wq;
	ba_wq = opairshare_ba_wq;
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
    hrtimer_cancel(&opairshare_collect_timer);
    queue_work(wq, &opairshare_bridge_work);
	flush_workqueue(wq);
	if (ba_wq)
		flush_workqueue(ba_wq);
	if (!wait_event_timeout(opairshare_bridge_wait, !atomic64_read(&opairshare_bridge_pending),
				msecs_to_jiffies(3000))) {
		pr_err("OPAIRSHAREBRIDGEDRAIN: vdev=%u pending=%lld timeout; retain resources\n",
			id, (long long)atomic64_read(&opairshare_bridge_pending));
		return -ETIMEDOUT;
	}
	pr_info("OPAIRSHAREBRIDGEDRAIN: vdev=%u pending=0\n", id);
	return 0;
}

int opairshare_pas_mgmt_pause(uint8_t id)
{
	int ret;
	mutex_lock(&opairshare_bridge_lifecycle);
	ret = opairshare_bridge_pause_locked(id);
	mutex_unlock(&opairshare_bridge_lifecycle);
	return ret;
}

void opairshare_pas_mgmt_resume(uint8_t id, uint16_t freq)
{
	unsigned long flags;
	mutex_lock(&opairshare_bridge_lifecycle);
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (opairshare_bridge_wq && opairshare_bridge_id == id && !READ_ONCE(opairshare_target_fault) &&
	    !opairshare_channel_fault && !opairshare_channel_busy) {
		opairshare_bridge_freq = freq;
		opairshare_bridge_accepting = true;
		opairshare_flow_maybe_wake_locked();
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	mutex_unlock(&opairshare_bridge_lifecycle);
}

int opairshare_pas_mgmt_stop(uint8_t id)
{
	struct workqueue_struct *wq, *ba_wq;
	unsigned long flags;
	int ret;
	opairshare_coex_modem_restore();
	mutex_lock(&opairshare_bridge_lifecycle);
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (opairshare_bridge_wq && opairshare_bridge_id == id) {
		opairshare_channel_fault = true;
		opairshare_channel_busy = false;
		if (!++opairshare_channel_cookie)
			++opairshare_channel_cookie;
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	ret = opairshare_bridge_pause_locked(id);
	if (ret) {
		mutex_unlock(&opairshare_bridge_lifecycle);
		return ret;
	}
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	if (opairshare_bridge_id != id) {
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		mutex_unlock(&opairshare_bridge_lifecycle);
		return 0;
	}
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	ret = opairshare_rx_filter_clear_locked(id);
	if (ret) {
		mutex_unlock(&opairshare_bridge_lifecycle);
		return ret;
	}
	opairshare_pas_rx_order_end(NULL);
	ret = opairshare_target_stop(cds_get_context(QDF_MODULE_ID_WMA), id);
	if (ret) {
		mutex_unlock(&opairshare_bridge_lifecycle);
		return ret;
	}
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	ret = opairshare_flow_forget_locked();
	if (ret) {
		spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
		mutex_unlock(&opairshare_bridge_lifecycle);
		return ret;
	}
	wq = opairshare_bridge_wq;
	ba_wq = opairshare_ba_wq;
	opairshare_channel_reset();
	opairshare_bridge_wq = NULL;
	opairshare_ba_wq = NULL;
	opairshare_bridge_id = WLAN_INVALID_VDEV_ID;
	opairshare_bridge_freq = 0;
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	if (ba_wq)
		destroy_workqueue(ba_wq);
	if (wq)
		destroy_workqueue(wq);
	mutex_unlock(&opairshare_bridge_lifecycle);
	return 0;
}

/*
 * Force teardown for the paths that run *after* the firmware is gone, i.e. the
 * SSR force-cleanup branch of wlan_hdd_wondertap_unregister_ops().  It
 * deliberately does not do what opairshare_pas_mgmt_stop() does, because none
 * of that can succeed there:
 *
 *   - the drain handshake waits for completions the dead MAC owes us, so it
 *     returns -ETIMEDOUT and takes the fifteen-second vdev teardown timeout
 *     with it,
 *   - opairshare_rx_filter_clear_locked() and opairshare_target_stop() are WMI
 *     round trips into the reinitialising firmware,
 *   - opairshare_flow_control_locked() would only re-enable queues on a netdev
 *     that is being destroyed.
 *
 * What it must do is release the *software* references, because the netdev
 * refcount is what decides whether unregister_netdevice() ever returns.  The
 * bridge workqueue is left alone on purpose: destroying it here would flush a
 * worker that is still trying to submit to a reinitialising MAC, and we run
 * under RTNL, so a stall would be unbounded rather than merely slow.  Every
 * SSR recovery is followed by a module reload, which reclaims it.
 */
void opairshare_pas_mgmt_abandon(uint8_t id)
{
	extern void opairshare_sta_bss_abandon(void);
	unsigned long flags;
	unsigned int held;

	/* Firmware is gone during SSR; only reset software state without WMI send. */
	atomic_set(&opairshare_coex_modem_suppressed, 0);
	atomic_set(&opairshare_mcc_quota_applied, 0);
	WRITE_ONCE(opairshare_mcc_rtscts_vdev, WLAN_INVALID_VDEV_ID);
	WRITE_ONCE(opairshare_mcc_lat_freq, 0);
	opairshare_mcc_mas_saved = false;
	WRITE_ONCE(passthru_coex_modem_active, false);
	mutex_lock(&opairshare_bridge_lifecycle);
	spin_lock_irqsave(&opairshare_bridge_lock, flags);
	opairshare_bridge_accepting = false;
	opairshare_channel_reset();
	opairshare_flow_force_forget_locked();
	held = !!opairshare_flow_dev;
	spin_unlock_irqrestore(&opairshare_bridge_lock, flags);
	opairshare_rx_filter_abandon_locked();
	opairshare_pas_rx_order_end(NULL);
	opairshare_target_abandon(cds_get_context(QDF_MODULE_ID_WMA), id);
	opairshare_sta_bss_abandon();
	mutex_unlock(&opairshare_bridge_lifecycle);
	pr_info("OPAIRSHAREABANDON: vdev=%u pending=%lld still_held=%u puts=%llu\n",
		id, (long long)atomic64_read(&opairshare_bridge_pending), held,
		(unsigned long long)opairshare_flow_puts);
}
#include "wma_opairshare_awdl_ba.h"
#endif
