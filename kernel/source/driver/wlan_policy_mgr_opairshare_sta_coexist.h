/* SPDX-License-Identifier: GPL-2.0-only */
/* Included by policy_mgr_get_set_utils.c after native PM helpers. */
#include <linux/moduleparam.h>

/* No changes to ordinary personas until explicitly enabled at module load. */
static unsigned int passthru_sta_coexist;
module_param(passthru_sta_coexist, uint, 0444);
MODULE_PARM_DESC(passthru_sta_coexist,
	"Fixed149 STA coexistence: 0=legacy, 1=DBS 2.4G, 2=DBS+same149 SCC, 3=DBS+5G non-DFS MCC, 4=DBS+any 5G MCC");

bool policy_mgr_opairshare_sta_coexist_enabled(void)
{
	unsigned int mode = READ_ONCE(passthru_sta_coexist);

	return mode >= 1 && mode <= 4;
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

/* Snapshot frequencies under the native list lock; never retain list indices
 * across an unlock. Only a single STA/PAS pair is eligible. Other concurrency
 * combinations continue through the native tables and restrictions.
 */
static bool opairshare_sta_counterpart(struct wlan_objmgr_psoc *psoc,
				enum policy_mgr_con_mode mode,
				uint32_t *other_freq, uint32_t *total)
{
	struct policy_mgr_psoc_priv_obj *pm_ctx;
	enum policy_mgr_con_mode other;
	uint32_t i, own = 0, opposite = 0, frequency = 0, count = 0;
	bool unexpected = false;

	if (!policy_mgr_opairshare_sta_coexist_enabled())
		return false;
	if (mode != PM_STA_MODE && mode != PM_PASSTHRU_MODE)
		return false;
	pm_ctx = policy_mgr_get_context(psoc);
	if (!pm_ctx)
		return false;
	other = mode == PM_STA_MODE ? PM_PASSTHRU_MODE : PM_STA_MODE;
	qdf_mutex_acquire(&pm_ctx->qdf_conc_list_lock);
	for (i = 0; i < MAX_NUMBER_OF_CONC_CONNECTIONS; i++) {
		if (!pm_conc_connection_list[i].in_use)
			continue;
		count++;
		if (pm_conc_connection_list[i].mode == other) {
			opposite++;
			frequency = pm_conc_connection_list[i].freq;
		} else if (pm_conc_connection_list[i].mode == mode) {
			own++;
		} else {
			unexpected = true;
		}
	}
	qdf_mutex_release(&pm_ctx->qdf_conc_list_lock);
	if (unexpected || opposite != 1 || own > 1 || !frequency)
		return false;
	*other_freq = frequency;
	*total = count;
	return true;
}

bool policy_mgr_opairshare_sta_pcl_override(struct wlan_objmgr_psoc *psoc,
				     enum policy_mgr_con_mode mode)
{
	uint32_t frequency, total;

	/* Allow both initial connect (total==1: counterpart only) and roam/switch
	 * (total==2: single STA + single PAS, enforced by opairshare_sta_counterpart).
	 */
	return opairshare_sta_counterpart(psoc, mode, &frequency, &total) &&
	       (total == 1 || total == 2);
}

bool policy_mgr_opairshare_sta_freq_allowed(struct wlan_objmgr_psoc *psoc,
				     enum policy_mgr_con_mode mode,
				     uint32_t freq)
{
	uint32_t other, total, sta, pas;
	unsigned int coex;

	if (!freq || !opairshare_sta_counterpart(psoc, mode, &other, &total))
		return false;
	sta = mode == PM_STA_MODE ? freq : other;
	pas = mode == PM_PASSTHRU_MODE ? freq : other;
	/* Existing AWDL matcher/session implementation is fixed149 only. */
	if (pas != 5745)
		return false;
	coex = READ_ONCE(passthru_sta_coexist);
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
