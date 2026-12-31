//! The part of Hearth desktop that is not a window.
//!
//! - [`server_url`]: the address as typed, tidied
//! - [`secrets`]: the pairing token in the system keyring
//! - [`link`]: one WebSocket to the server, with hello, reconnect and request/answer matching
//! - [`api`]: the REST calls (chat list, profiles, server info)
//! - [`transcript`]: a chat as the screen needs it, built from entries and live events (pure)
//! - [`chat`]: one open chat: attach, catch up, send, Stop, approvals
//! - [`cache`]: the saved copy of a chat on disk
//! - [`chat_list`]: the list's sections, little times and marks
//! - [`find`]: finding words inside one chat
//! - [`draft`]: what happens to the message box when a message comes back
//! - [`markdown`]: assistant text cut into blocks the screen draws natively
//! - [`rich`] and the other `rich_*`: cards, charts, forms and layouts inside a reply
//! - [`steps`]: work steps in plain words
//!
//! Nothing in here logs the token or prints server replies.

pub mod access;
pub mod again;
pub mod aloud;
pub mod api;
pub mod approval;
pub mod attach;
pub mod auto_ship;
pub mod backoff;
pub mod brain;
pub mod cache;
pub mod chat;
pub mod chat_cards;
pub mod chat_list;
pub mod cleared;
pub mod commands;
pub mod connector;
pub mod connectors;
pub mod controls;
pub mod delete_chat;
pub mod dictation;
pub mod doc;
pub mod draft;
pub mod files;
pub mod find;
pub mod hub;
pub mod ids;
pub mod inbox;
pub mod json;
pub mod layout;
pub mod link;
pub mod links;
pub mod listed;
pub mod live;
pub mod markdown;
pub mod models;
pub mod new_chat;
pub mod new_project;
pub mod notify;
pub mod own_models;
pub mod panel;
pub mod parts;
pub mod pictures;
pub mod projects;
pub mod questions;
pub mod recordings;
pub mod reminders;
pub mod rich;
pub mod rich_axis;
pub mod rich_blocks;
pub mod rich_calc;
pub mod rich_copy;
pub mod rich_flow;
pub mod rich_json;
pub mod rich_net;
pub mod rich_page;
pub mod rich_pieces;
pub mod rich_sheet;
pub mod rich_store;
pub mod rich_sub;
pub mod rich_table;
pub mod rich_tex;
pub mod rich_time;
pub mod rich_ui;
pub mod secrets;
pub mod server_url;
pub mod side;
pub mod speech;
pub mod speed;
pub mod spring;
pub mod steps;
pub mod tracker;
pub mod transcript;
pub mod update;
pub mod usage;
pub mod wire;
pub mod work;

pub use server_url::ServerUrl;
