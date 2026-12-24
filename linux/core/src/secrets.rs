//! The pairing token, kept in the system keyring (Secret Service: GNOME Keyring, KWallet, …).
//!
//! The token is never written to a file by this app, never logged, and never shown again after
//! it is typed. One token is kept per server address.

use std::collections::HashMap;

const APP_ID: &str = "dev.dickey.Hearth";

/// What is kept: the token of a server, or the key of an address that speaks.
#[derive(Clone, Copy)]
enum Kind {
    Token,
    VoiceKey,
}

fn attrs(kind: Kind, server: &str) -> HashMap<&str, &str> {
    let kind = match kind {
        Kind::Token => "pairing-token",
        Kind::VoiceKey => "voice-key",
    };
    HashMap::from([("application", APP_ID), ("kind", kind), ("server", server)])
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

async fn store(kind: Kind, label: &str, server: &str, secret: &str) -> Result<(), KeyringProblem> {
    let keyring = open().await?;
    keyring.create_item(label, &attrs(kind, server), secret, true).await.map_err(|_| KeyringProblem::Unavailable)
}

async fn load(kind: Kind, server: &str) -> Result<Option<String>, KeyringProblem> {
    let keyring = open().await?;
    let items = keyring.search_items(&attrs(kind, server)).await.map_err(|_| KeyringProblem::Unavailable)?;
    let Some(item) = items.first() else { return Ok(None) };
    let secret = item.secret().await.map_err(|_| KeyringProblem::Unavailable)?;
    Ok(secret.as_str().map(str::to_owned).filter(|t| !t.is_empty()))
}

async fn delete(kind: Kind, server: &str) {
    if let Ok(keyring) = oo7::Keyring::new().await {
        let _ = keyring.delete(&attrs(kind, server)).await;
    }
}

/// Stores the token for `server`, replacing an earlier one.
pub async fn store_token(server: &str, token: &str) -> Result<(), KeyringProblem> {
    store(Kind::Token, &format!("Hearth ({server})"), server, token).await
}

/// The stored token for `server`, if there is one.
pub async fn load_token(server: &str) -> Result<Option<String>, KeyringProblem> {
    load(Kind::Token, server).await
}

/// Forgets the token for `server`.
pub async fn delete_token(server: &str) {
    delete(Kind::Token, server).await;
}

/// Stores the key of the speech address `address`, replacing an earlier one.
pub async fn store_voice_key(address: &str, key: &str) -> Result<(), KeyringProblem> {
    store(Kind::VoiceKey, &format!("Hearth voice ({address})"), address, key).await
}

/// The stored key of the speech address `address`, if there is one.
pub async fn load_voice_key(address: &str) -> Result<Option<String>, KeyringProblem> {
    load(Kind::VoiceKey, address).await
}

/// Forgets the key of `address`.
pub async fn delete_voice_key(address: &str) {
    delete(Kind::VoiceKey, address).await;
}
