//! The pairing token, kept in the system keyring (Secret Service: GNOME Keyring, KWallet, …).
//!
//! The token is never written to a file by this app, never logged, and never shown again after
//! it is typed. One token is kept per server address.

use std::collections::HashMap;

const APP_ID: &str = "dev.dickey.Hearth";

fn attrs(server: &str) -> HashMap<&str, &str> {
    HashMap::from([("application", APP_ID), ("kind", "pairing-token"), ("server", server)])
}

/// Why the keyring gave or took nothing.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeyringProblem {
    /// It is locked, and was not unlocked when the desktop asked.
    Locked,
    /// There is none, or it does not answer.
    Unavailable,
}

impl KeyringProblem {
    /// One plain line for the first screen, when the token was to be read.
    pub fn plain(self) -> &'static str {
        match self {
            KeyringProblem::Locked => "Your keyring is locked, so the saved token could not be read. Unlock it and start Hearth again, or enter the token here.",
            KeyringProblem::Unavailable => "The system keyring could not be read. Enter the token to connect.",
        }
    }
}

/// The keyring, unlocked: when it is locked the desktop asks the person for its password.
async fn open() -> Result<oo7::Keyring, KeyringProblem> {
    let keyring = oo7::Keyring::new().await.map_err(|_| KeyringProblem::Unavailable)?;
    if keyring.is_locked().await.unwrap_or(false) {
        let _ = keyring.unlock().await;
        if keyring.is_locked().await.unwrap_or(true) {
            return Err(KeyringProblem::Locked);
        }
    }
    Ok(keyring)
}

/// Stores the token for `server`, replacing an earlier one.
pub async fn store_token(server: &str, token: &str) -> Result<(), KeyringProblem> {
    let keyring = open().await?;
    keyring.create_item(&format!("Hearth ({server})"), &attrs(server), token, true).await.map_err(|_| KeyringProblem::Unavailable)
}

/// The stored token for `server`, if there is one.
pub async fn load_token(server: &str) -> Result<Option<String>, KeyringProblem> {
    let keyring = open().await?;
    let items = keyring.search_items(&attrs(server)).await.map_err(|_| KeyringProblem::Unavailable)?;
    let Some(item) = items.first() else { return Ok(None) };
    let secret = item.secret().await.map_err(|_| KeyringProblem::Unavailable)?;
    Ok(secret.as_str().map(str::to_owned).filter(|t| !t.is_empty()))
}

/// Forgets the token for `server`.
pub async fn delete_token(server: &str) {
    if let Ok(keyring) = oo7::Keyring::new().await {
        let _ = keyring.delete(&attrs(server)).await;
    }
}
