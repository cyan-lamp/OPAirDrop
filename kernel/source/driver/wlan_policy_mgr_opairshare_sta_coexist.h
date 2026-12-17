/* SPDX-License-Identifier: GPL-2.0-only */
/* Included by policy_mgr_get_set_utils.c after native PM helpers. */
#include <linux/moduleparam.h>

/* No changes to ordinary personas until explicitly enabled at module load.
 * Runtime-writable (0644) so coexistence level can be tuned or reverted to 0
 * without reloading the module.
 */
static unsigned int passthru_sta_coexist;
module_param(passthru_sta_coexist, uint, 0644);
MODULE_PARM_DESC(passthru_sta_coexist,
	"Fixed149 coexistence: 0=legacy, 1=DBS 2.4G, 2=DBS+same149 SCC, 3=DBS+5G non-DFS MCC, 4=DBS+any 5G MCC, 5=Full-band(6G/MLO/SAP/Dual-WLAN)");

bool policy_mgr_opairshare_sta_coexist_enabled(void)
{
	unsigned int mode = READ_ONCE(passthru_sta_coexist);

	return mode >= 1 && mode <= 5;
}

bool policy_mgr_opairshare_is_full_coexist(void)
{
	return READ_ONCE(passthru_sta_coexist) == 5;
}

uint8_t policy_mgr_opairshare_pas_mac(struct wlan_objmgr_psoc *psoc)
{
	struct policy_mgr_psoc_priv_obj *pm_ctx;
	uint32_t i;
	uint8_t mac = 0xff;

	if (!psoc || !policy_mgr_opairshare_sta_coexist_enabled())
		return 0xff;
	pm_ctx = policy_mgr_get_context(psoc);
	if (!pm_ctx)
		return 0xff;
	qdf_mutex_acquire(&pm_ctx->qdf_conc_list_lock);
	for (i = 0; i < MAX_NUMBER_OF_CONC_CONNECTIONS; i++) {
		if (pm_conc_connection_list[i].in_use &&
		    pm_conc_connection_list[i].mode == PM_PASSTHRU_MODE) {
			mac = pm_conc_connection_list[i].mac;
			break;
		}
	}
	qdf_mutex_release(&pm_ctx->qdf_conc_list_lock);
	return mac;
}

static bool opairshare_freq_is_24g(uint32_t f)
{
	return f >= 2412 && f <= 2484;
}

static bool opairshare_freq_is_5g(uint32_t f)
{
	return f >= 5180 && f <= 5885;
}

static bool opairshare_freq_is_6g(uint32_t f)
{
	return f >= 5955 && f <= 7115;
}

/* Snapshot frequencies under the native list lock; never retain list indices
 * across an unlock.
 *
 * Modes 1..4 (legacy): strictly a single STA/PAS pair.
 * Mode 5 (full coexistence): topology-aware 2-port and 3-port validation for
 * STA, Wi-Fi 7 MLO-STA, Dual-STA, and SAP alongside fixed149 PASSTHRU.
 */
static bool opairshare_sta_counterpart(struct wlan_objmgr_psoc *psoc,
				enum policy_mgr_con_mode mode,
				uint32_t *other_freq, uint32_t *total)
{
	struct policy_mgr_psoc_priv_obj *pm_ctx;
	enum policy_mgr_con_mode other;
	uint32_t i, own = 0, opposite = 0, frequency = 0, pas_freq = 0, count = 0;
	uint32_t pas_cnt = 0, sta_cnt = 0, sap_cnt = 0;
	bool unexpected = false;
	unsigned int coex;

	if (!policy_mgr_opairshare_sta_coexist_enabled())
		return false;
	coex = READ_ONCE(passthru_sta_coexist);
	if (coex <= 4) {
		if (mode != PM_STA_MODE && mode != PM_PASSTHRU_MODE)
			return false;
	} else {
		if (mode != PM_STA_MODE && mode != PM_PASSTHRU_MODE &&
		    mode != PM_SAP_MODE)
			return false;
	}
	pm_ctx = policy_mgr_get_context(psoc);
	if (!pm_ctx)
		return false;
	other = mode == PM_STA_MODE ? PM_PASSTHRU_MODE : PM_STA_MODE;
	qdf_mutex_acquire(&pm_ctx->qdf_conc_list_lock);
	for (i = 0; i < MAX_NUMBER_OF_CONC_CONNECTIONS; i++) {
		enum policy_mgr_con_mode cmode;

		if (!pm_conc_connection_list[i].in_use)
			continue;
		cmode = pm_conc_connection_list[i].mode;
		count++;
		if (cmode == PM_PASSTHRU_MODE) {
			pas_cnt++;
			pas_freq = pm_conc_connection_list[i].freq;
		} else if (cmode == PM_STA_MODE)
			sta_cnt++;
		else if (cmode == PM_SAP_MODE)
			sap_cnt++;
		else
			unexpected = true;

		if (cmode == other) {
			opposite++;
			frequency = pm_conc_connection_list[i].freq;
		} else if (cmode == mode) {
			own++;
		}
	}
	qdf_mutex_release(&pm_ctx->qdf_conc_list_lock);

	if (coex <= 4) {
		if (unexpected || sap_cnt || opposite != 1 || own > 1 || !frequency)
			return false;
		*other_freq = frequency;
		*total = count;
		return true;
	}

	/* Mode 5: require PASSTHRU to be either the candidate or already active,
	 * and reject unsupported personas (P2P/NAN/etc.).
	 */
	if (unexpected)
		return false;
	if (mode == PM_PASSTHRU_MODE) {
		if (pas_cnt > 1 || (sta_cnt + sap_cnt) == 0 || (sta_cnt + sap_cnt) > 2)
			return false;
	} else {
		if (pas_cnt != 1 || (sta_cnt + sap_cnt) > 2)
			return false;
	}
	*other_freq = (mode == PM_PASSTHRU_MODE) ? frequency : (pas_freq ? pas_freq : 5745);
	*total = count;
	return true;
}

bool policy_mgr_opairshare_sta_pcl_override(struct wlan_objmgr_psoc *psoc,
				     enum policy_mgr_con_mode mode)
{
	uint32_t frequency, total;

	/* Allow initial connect (total==1), 2-port roam/switch (total==2), and
	 * 3-port full-coexist topologies (total==3 in mode 5).
	 */
	if (!opairshare_sta_counterpart(psoc, mode, &frequency, &total))
		return false;
	if (policy_mgr_opairshare_is_full_coexist())
		return total >= 1 && total <= 3;
	return total == 1 || total == 2;
}

static bool opairshare_same_band(uint32_t a, uint32_t b)
{
	if (opairshare_freq_is_24g(a) && opairshare_freq_is_24g(b))
		return true;
	if (opairshare_freq_is_5g(a) && opairshare_freq_is_5g(b))
		return true;
	if (opairshare_freq_is_6g(a) && opairshare_freq_is_6g(b))
		return true;
	return false;
}

static bool opairshare_full_topology_allowed(struct wlan_objmgr_psoc *psoc,
					     enum policy_mgr_con_mode mode,
					     uint32_t freq, bool for_scan)
{
	struct policy_mgr_psoc_priv_obj *pm_ctx;
	uint32_t freqs[MAX_NUMBER_OF_CONC_CONNECTIONS + 1];
	uint32_t unique[MAX_NUMBER_OF_CONC_CONNECTIONS + 1];
	uint32_t n_freqs = 0, n_unique = 0, i, j;
	uint32_t pas_freq = 0, sap_freq = 0;
	uint32_t n_5g_non_pas = 0, n_24g = 0, n_6g = 0;
	bool has_dbs, has_sbs, skipped_roam_sta = false;

	pm_ctx = policy_mgr_get_context(psoc);
	if (!pm_ctx)
		return false;

	/* Snapshot existing active channels plus the candidate connection. */
	qdf_mutex_acquire(&pm_ctx->qdf_conc_list_lock);
	for (i = 0; i < MAX_NUMBER_OF_CONC_CONNECTIONS; i++) {
		enum policy_mgr_con_mode cmode;
		uint32_t cfreq;

		if (!pm_conc_connection_list[i].in_use)
			continue;
		cmode = pm_conc_connection_list[i].mode;
		cfreq = pm_conc_connection_list[i].freq;
		if (cmode != PM_STA_MODE && cmode != PM_SAP_MODE &&
		    cmode != PM_PASSTHRU_MODE) {
			qdf_mutex_release(&pm_ctx->qdf_conc_list_lock);
			return false;
		}
		if (cmode == PM_PASSTHRU_MODE) {
			pas_freq = cfreq;
		} else if (cmode == PM_SAP_MODE) {
			if (for_scan && mode == PM_SAP_MODE)
				continue;
			sap_freq = cfreq;
		} else if (cmode == PM_STA_MODE && mode == PM_STA_MODE) {
			/* Scanning does not add a permanent concurrent port;
			 * same-band STA roam/PCL replaces the existing channel.
			 */
			if (for_scan)
				continue;
			if (!skipped_roam_sta && cfreq &&
			    opairshare_same_band(cfreq, freq)) {
				skipped_roam_sta = true;
				continue;
			}
		}
		if (cfreq && n_freqs < ARRAY_SIZE(freqs) - 1)
			freqs[n_freqs++] = cfreq;
	}
	qdf_mutex_release(&pm_ctx->qdf_conc_list_lock);

	if (mode == PM_PASSTHRU_MODE)
		pas_freq = freq;
	else if (mode == PM_SAP_MODE)
		sap_freq = freq;

	/* AWDL matcher/session supports social channels 149 (5745) and 44 (5220). */
	if (pas_freq != 5745 && pas_freq != 5220)
		return false;
	if (!opairshare_freq_is_24g(freq) && !opairshare_freq_is_5g(freq) &&
	    !opairshare_freq_is_6g(freq))
		return false;

	freqs[n_freqs++] = freq;

	/* Deduplicate unique channels across all active + candidate ports. */
	for (i = 0; i < n_freqs; i++) {
		bool dup = false;

		for (j = 0; j < n_unique; j++) {
			if (unique[j] == freqs[i]) {
				dup = true;
				break;
			}
		}
		if (!dup) {
			unique[n_unique++] = freqs[i];
			if (opairshare_freq_is_24g(freqs[i]))
				n_24g++;
			else if (opairshare_freq_is_6g(freqs[i]))
				n_6g++;
			else if (freqs[i] != pas_freq)
				n_5g_non_pas++;
		}
	}

	has_dbs = policy_mgr_is_hw_dbs_capable(psoc);
	has_sbs = policy_mgr_is_hw_sbs_capable(psoc);

	/* 2.4 GHz requires DBS capability when paired with 5 GHz PASSTHRU (ch 149 or ch 44). */
	if (n_24g > 0 && !has_dbs)
		return false;

	/* SAP on 5 GHz non-PAS channel is only safe if hardware SBS separates it from
	 * pas_freq (5745 or 5220 MHz); otherwise reject so userspace triggers arbitration.
	 */
	if (sap_freq && opairshare_freq_is_5g(sap_freq) && sap_freq != pas_freq) {
		if (!(has_sbs && policy_mgr_are_sbs_chan(psoc, sap_freq, pas_freq)))
			return false;
	}
	/* 6 GHz SAP + PASSTHRU also requires SBS separation. */
	if (sap_freq && opairshare_freq_is_6g(sap_freq)) {
		if (!(has_sbs && policy_mgr_are_sbs_chan(psoc, sap_freq, pas_freq)))
			return false;
	}

	/* <= 2 unique channels always fit cleanly on dual-MAC WCN7851 (SCC/DBS/SBS/2-ch MCC). */
	if (n_unique <= 2)
		return true;

	/* 3 unique channels (e.g. Wi-Fi 7 MLO 2.4G+6G + PAS, or 2.4G+other5G + PAS):
	 * allow ONLY when there is no SAP conflict, max 1 channel on 2.4G (own MAC via DBS),
	 * and the remaining high-band channels are <= 2 (so no MAC ever runs 3-channel MCC).
	 */
	if (n_unique == 3 && !sap_freq && has_dbs && n_24g == 1 &&
	    (n_6g + n_5g_non_pas) <= 1)
		return true;

	return false;
}

static bool opairshare_sta_freq_allowed_common(struct wlan_objmgr_psoc *psoc,
					       enum policy_mgr_con_mode mode,
					       uint32_t freq, bool for_scan)
{
	uint32_t other, total, sta, pas;
	unsigned int coex;

	if (!freq || !opairshare_sta_counterpart(psoc, mode, &other, &total))
		return false;
	coex = READ_ONCE(passthru_sta_coexist);
	if (coex == 5)
		return opairshare_full_topology_allowed(psoc, mode, freq, for_scan);

	sta = mode == PM_STA_MODE ? freq : other;
	pas = mode == PM_PASSTHRU_MODE ? freq : other;
	/* AWDL matcher/session supports social channels 149 (5745) and 44 (5220). */
	if (pas != 5745 && pas != 5220)
		return false;
	if (sta == pas)
		return coex >= 2;
	if (sta >= 2412 && sta <= 2484) {
		if (!policy_mgr_is_hw_dbs_capable(psoc))
			return false;
		return !policy_mgr_2_freq_same_mac_in_dbs(psoc, sta, pas);
	}
	/* mode 3: allow single 5 GHz non-DFS STA (UNII-1 ch 36-48, UNII-3 ch 149-165)
	 * alongside fixed149 PAS via firmware 5G MCC.
	 */
	if (coex == 3 &&
	    ((sta >= 5180 && sta <= 5240) || (sta >= 5745 && sta <= 5825)))
		return true;
	/* mode 4: diagnostic opt-in for any 5 GHz STA (including DFS ch 52-144). */
	if (coex == 4 && sta >= 5180 && sta <= 5885)
		return true;
	return false;
}

bool policy_mgr_opairshare_sta_freq_allowed(struct wlan_objmgr_psoc *psoc,
				     enum policy_mgr_con_mode mode,
				     uint32_t freq)
{
	return opairshare_sta_freq_allowed_common(psoc, mode, freq, false);
}

bool policy_mgr_opairshare_sta_scan_freq_allowed(struct wlan_objmgr_psoc *psoc,
					  enum policy_mgr_con_mode mode,
					  uint32_t freq)
{
	return opairshare_sta_freq_allowed_common(psoc, mode, freq, true);
}
