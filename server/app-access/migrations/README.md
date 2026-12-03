# App-access expiry indexes

`20261113-expiry-indexes.sql` adds two indexes to an existing app-access database.
The normal `schema.sql` includes the same definitions for fresh databases.
The migration changes no stored rows, authentication rules or expiry deadlines.

The email-state index lets expiry cleanup select expired rows directly. The
handoff parent index serves both branches of the existing expiry-or-parent
cleanup with indexes and avoids scanning handoffs for each SSO foreign-key
cascade. The small daily/monthly mail-budget table does not gain another index.

Apply this separately from Worker deployment after database service and quota
have recovered. First inspect the two tables' index metadata and the available
quota. Index creation performs one-time database work; do not loop or retry it
during an exhausted quota. Run the two idempotent statements, retain each
statement's result and resource metadata, then verify the index definitions and
the existing cleanup query plans. Do not use customer-row exports or repeated
full-table counts as a readiness check.

`node --test tests/app-access-cleanup-indexes.test.mjs` compares the actual
Worker cleanup queries before and after migration on fictional SQLite data.
It checks indexed query plans, repeat application, unchanged rows during index
creation, and identical cleanup results with foreign keys enabled.

## Messenger Hardened sign-in

`20261203-messenger-tools.sql` adds the subject-to-account links, one-use browser claims and an expiry index used by the optional Android Messenger sign-in. Before applying it to an existing D1 database, obtain its current Time Travel bookmark and verify the supplied definitions of `va_users` and `va_flows`. Execute the three idempotent statements and compare the resulting table and index definitions with the migration.

The accounts Worker accepts Messenger handoffs only when `MESSENGER_TOOLS_PUBLIC_SPKI` contains the base64 DER public key of the Stockholm Hardened issuer. Verify its SHA-256 against that host before making the Worker version active. An Android user consents in the profile for their Messenger account. Stockholm checks the account's verified email and current membership, then signs a 60-second proof for the current flow, browser, hosted app and page. The accounts Worker matches an existing verified web account, binds one Messenger identity to it, and consumes the proof once. The ordinary browser flow then issues a session limited to 12 hours. The Android app keeps both the Messenger access token and the signed proof outside the WebView.

Run `node --test tests/app-access-core.test.mjs` plus the isolated homeserver proof tests in `apps/messenger/server/tests/test_hardened_pilot_live.py` before promotion. After deployment, verify the existing sign-in page, anonymous bootstrap, and rejection of invalid proofs. The ordinary email-code flow remains available. Restoring the prior Worker version rolls back this feature without removing existing app accounts or altering their epoch.
