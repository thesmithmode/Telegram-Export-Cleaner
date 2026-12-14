# AI recap release acceptance

CI and an adapter smoke request do not prove that the deployed Telegram bot can recap an export. Keep the release acceptance open until the checks below pass.

1. Compare the candidate commit and published image digests with the running Java and worker image IDs. Record the AI-enabled state, production adapter, selected model and configured timeouts without dumping container environments.
2. Correlate reported incidents `export_42d2e74aff1f45b1` and `export_7961188ffa224cfb` using existing worker and application events, if retained. Distinguish application-side payload rejection, provider context rejection, provider overload and deadline. Do not recover private exports from backups or rerun a user request. If correlation is unavailable, record that and use fixtures.
3. In the deployed bot, use an authorized test Telegram account and dedicated capacity-limited test credentials. Add Z.ai and OpenRouter from the bot. Set a default, test a one-off alternate connection, and verify that the default is unchanged. Check rejected replacement and wrong-issuer handling.
4. Export a controlled fixture channel with an expected answer. Test a short export for both providers and a realistic-size export with `glm-4.5-flash`. Confirm that the answer reaches the same Telegram account. Check that follow-up questions use the same file and that ordinary exports still work.
5. Check recovery buttons with fixtures. A retry or alternate model must not ask for the source link or original instruction again. Check context limits, temporary failures, cancellation and repeated taps. Use deterministic integration tests for provider failures that cannot safely be induced in production, and label them accordingly.
6. Confirm the former Mini App credential endpoints reject requests and the admin dashboard is still authorized normally. A rollback must not reopen credential submission on the edge.

Record the deployed versions, test operation IDs, observed outcomes and any explicitly unverified case. Never record test keys, authentication headers, export contents or raw provider bodies.

## OpenRouter quota and queue checks

- On pushes to `dev` and `main`, the shared API workflow requires Z.ai and OpenRouter to return their synthetic identifiers. OpenRouter receives one request to `openrouter/free` without retries or paid fallback. A missing key, skipped suite or failed request blocks acceptance.
- During setup, the first model check can start immediately after the catalog has finished. Same-step rapid attempts, concurrent requests and provider capacity limits remain guarded. Free-tier accounts see the free router and eligible free model variants.
- In a busy bot, verify the displayed position among waiting tasks. While the provider works, the same card shows actual stages, not an invented percentage or ETA. Cancellation, timeout and success stop progress updates.
