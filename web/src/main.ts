/**
 * Entry point. Boots the router.
 *
 * The router itself owns the route table. `#/` shows the stepper
 * when setup is incomplete and the dashboard otherwise; `#/setup`
 * always shows the stepper (for manual re-runs); `#/settings` shows
 * the settings view.
 */

import * as router from "./router";
router.start();
