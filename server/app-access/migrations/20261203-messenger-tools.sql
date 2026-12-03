-- Only accounts already verified by this broker are eligible for a Messenger handoff.
CREATE TABLE IF NOT EXISTS va_messenger_tool_links (
  subject_hash TEXT PRIMARY KEY,
  user_id TEXT NOT NULL UNIQUE REFERENCES va_users(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS va_messenger_tool_claims (
  flow_id TEXT PRIMARY KEY REFERENCES va_flows(id) ON DELETE CASCADE,
  user_id TEXT NOT NULL REFERENCES va_users(id) ON DELETE CASCADE,
  epoch INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  consumed_by TEXT
);
CREATE INDEX IF NOT EXISTS va_messenger_tool_expiry ON va_messenger_tool_claims(expires_at);
