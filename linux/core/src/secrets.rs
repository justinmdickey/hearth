//! The pairing token, kept in the system keyring (Secret Service: GNOME Keyring, KWallet, …).
//!
//! The token is never written to a file by this app, never logged, and never shown again after
//! it is typed. One token is kept per server address.

use std::collections::HashMap;

const APP_ID: &str = "dev.dickey.Hearth";

fn attrs(server: &str) -> HashMap<&str, &str> {
    HashMap::from([("application", APP_ID), ("kind", "pairing-token"), ("server", server)])
}

/// Stores the token for `server`, replacing an earlier one.
pub async fn store_token(server: &str, token: &str) -> Result<(), String> {
    let keyring = oo7::Keyring::new().await.map_err(|_| "The system keyring is not available".to_owned())?;
    keyring
        .create_item(&format!("Hearth ({server})"), &attrs(server), token, true)
        .await
        .map_err(|_| "The system keyring refused to store the token".to_owned())
}

/// The stored token for `server`, if there is one.
pub async fn load_token(server: &str) -> Option<String> {
    let keyring = oo7::Keyring::new().await.ok()?;
    let items = keyring.search_items(&attrs(server)).await.ok()?;
    let secret = items.first()?.secret().await.ok()?;
    secret.as_str().map(str::to_owned).filter(|t| !t.is_empty())
}

/// Forgets the token for `server`.
pub async fn delete_token(server: &str) {
    if let Ok(keyring) = oo7::Keyring::new().await {
        let _ = keyring.delete(&attrs(server)).await;
    }
}
