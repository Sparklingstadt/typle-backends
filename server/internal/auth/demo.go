package auth

import "time"

// DemoSession is how long a demo login lasts (DEMO_SESSION_MS of src/server/demoLogin.ts): 2 days instead of the usual
// 30, long enough to outlive one daily reset, short enough that the shared account's sessions do not pile up.
const DemoSession = 2 * 24 * time.Hour
