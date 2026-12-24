//! Where a list stands: on its way, here, or not to be had. An empty list says "none" only when
//! the server gave it.

/// What an empty list may say.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Listed {
    #[default]
    Loading,
    Ready,
    Failed,
}

impl Listed {
    /// The line in the place of the rows: `none` = there are none, `failed` = the list did not come.
    pub fn line<'a>(self, none: &'a str, failed: &'a str) -> &'a str {
        match self {
            Listed::Loading => "Loading",
            Listed::Ready => none,
            Listed::Failed => failed,
        }
    }

    /// The server gave the list.
    pub fn came(&mut self) {
        *self = Listed::Ready;
    }

    /// The server could not be asked. A list that is here stays: it is only not the newest.
    pub fn lost(&mut self) {
        if *self != Listed::Ready {
            *self = Listed::Failed;
        }
    }

    /// Asked again by the person: that is not a failure any more.
    pub fn again(&mut self) {
        if *self == Listed::Failed {
            *self = Listed::Loading;
        }
    }
}

/// The lists of a profile that stand beside each other.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Lists {
    pub chats: Listed,
    pub projects: Listed,
    pub archived: Listed,
    /// The chats of the project that is open.
    pub page: Listed,
}

impl Lists {
    pub fn all(&mut self) -> [&mut Listed; 4] {
        [&mut self.chats, &mut self.projects, &mut self.archived, &mut self.page]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_empty_list_says_none_only_when_the_server_gave_it() {
        let mut l = Listed::default();
        let says = |l: Listed| l.line("No chats", "Couldn’t load the chats").to_owned();
        assert_eq!(says(l), "Loading");
        l.lost();
        assert_eq!(says(l), "Couldn’t load the chats");
        l.again();
        assert_eq!(says(l), "Loading");
        l.came();
        assert_eq!(says(l), "No chats");
        l.lost();
        l.again();
        assert_eq!(l, Listed::Ready, "what is here stays when a later look fails");
    }
}
