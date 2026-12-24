//! Opens an older chat that an answer links to, at the message it means.

use std::rc::Rc;

use adw::prelude::*;
use gtk::{gio, glib};
use hearth_core::links::{self, ChatLink};

use super::App;
use crate::rt;

/// What a link in any text calls, wherever it stands.
pub const OPEN: &str = "win.chat-link";

pub fn wire(app: &Rc<App>) {
    let action = gio::SimpleAction::new("chat-link", Some(glib::VariantTy::STRING));
    let weak = Rc::downgrade(app);
    action.connect_activate(move |_, target| {
        let link = target.and_then(|t| t.str()).and_then(links::chat_link);
        if let (Some(app), Some(link)) = (weak.upgrade(), link) {
            app.follow_chat_link(link);
        }
    });
    app.window.add_action(&action);
}

impl App {
    /// Opens it in the profile on the screen: a link never changes the profile.
    fn follow_chat_link(self: &Rc<Self>, link: ChatLink) {
        let found = self.session.borrow().as_ref().map(|s| (s.api.clone(), s.profile.clone(), s.chats.iter().any(|c| c.id == link.chat && (c.profile.is_empty() || c.profile == s.profile))));
        let Some((api, profile, listed)) = found else { return };
        if listed {
            return self.open_chat_at(&link.chat, None, link.message.as_deref());
        }
        let (app, generation) = (self.clone(), self.generation.get());
        glib::spawn_future_local(async move {
            let id = link.chat.clone();
            let found = rt::net(async move { api.chat(&id).await }).await;
            if app.generation.get() != generation {
                return;
            }
            // Another profile was chosen while the server was asked.
            let still = app.session.borrow().as_ref().is_some_and(|s| s.profile == profile);
            match found {
                Ok(Some(chat)) if still && (chat.profile.is_empty() || chat.profile == profile) => app.open_chat_at(&link.chat, Some(&chat.session_id), link.message.as_deref()),
                Ok(Some(_)) => app.say_at_bottom(links::ELSEWHERE, false),
                Ok(None) => app.say_at_bottom(links::GONE, false),
                Err(e) => app.say_at_bottom(&e.plain(), false),
            }
        });
    }

    /// Opens a chat at one of its messages, or as always when that is not known.
    pub fn open_chat_at(self: &Rc<Self>, chat: &str, session: Option<&str>, message: Option<&str>) {
        self.open_chat_in(chat, session.filter(|s| !s.is_empty()), true);
        if let Some(message) = message {
            self.shell.pane.go_to(message);
        }
    }
}
