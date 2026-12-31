//! The two programs built from this crate.

/// `traceway` reads. `traceway-write` can change things too, and keeps a login of its own.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Edition {
    Read,
    Write,
}

impl Edition {
    pub fn can_write(self) -> bool {
        self == Self::Write
    }

    /// The name of the program, and of the folders its files are in.
    pub fn binary(self) -> &'static str {
        match self {
            Self::Read => "traceway",
            Self::Write => "traceway-write",
        }
    }

    pub fn about(self) -> &'static str {
        match self {
            Self::Read => "CLI for the Traceway observability platform (read-only)",
            Self::Write => "CLI for the Traceway observability platform, with write access",
        }
    }

    /// What a login asks for.
    pub fn scope(self) -> &'static str {
        match self {
            Self::Read => "traceway:read",
            Self::Write => "traceway:write",
        }
    }

    /// The OAuth client a device login is for. It decides the scope of the tokens.
    pub fn client_id(self) -> &'static str {
        match self {
            Self::Read => "traceway-cli",
            Self::Write => "traceway-cli-write",
        }
    }
}
