//! The country a request comes from.

use std::{
    env, fs, io,
    net::IpAddr,
    sync::{Arc, LazyLock, Mutex, RwLock},
    time::{Duration, Instant, SystemTime},
};

use crate::{monitoring, unwind::Lock};

type Countries = maxminddb::Reader<Vec<u8>>;

/// The country database, read into memory because an operator replaces the file in place.
struct Database {
    path: String,
    reader: RwLock<Option<Arc<Countries>>>,
    read: Mutex<(Option<SystemTime>, Instant)>,
}

impl Database {
    fn load(&self, modified: &mut Option<SystemTime>) -> std::result::Result<(), String> {
        let text = |e: io::Error| format!("GEOIP_DB_PATH: {e}");
        let changed = fs::metadata(&self.path).and_then(|m| m.modified());
        let changed = Some(changed.map_err(text)?);
        if *modified != changed {
            let reader = Countries::from_source(fs::read(&self.path).map_err(text)?);
            let reader = reader.map_err(|e| {
                format!("GEOIP_DB_PATH {} is not a MaxMind DB file: {e}", self.path)
            })?;
            *self.reader.write().unwrap_or_else(|e| e.into_inner()) = Some(Arc::new(reader));
            *modified = changed;
        }
        Ok(())
    }

    fn country(&self, ip: IpAddr) -> Option<String> {
        // One request an hour looks whether the file was replaced; the others keep their reader.
        if let Ok(mut read) = self.read.try_lock()
            && read.0.is_some()
            && read.1.elapsed() >= Duration::from_secs(3600)
        {
            read.1 = Instant::now();
            if let Err(e) = self.load(&mut read.0) {
                monitoring::capture_error("geoip: reloading the country database", &e);
            }
        }
        let reader = self
            .reader
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()?;
        let path = maxminddb::path!["country", "iso_code"];
        let found = reader.lookup(ip.to_canonical()).ok()?;
        found.decode_path::<String>(&path).ok()?
    }
}

static COUNTRIES: LazyLock<Database> = LazyLock::new(|| {
    let database = Database {
        path: env::var("GEOIP_DB_PATH").unwrap_or_default().trim().into(),
        reader: RwLock::default(),
        read: Mutex::new((None, Instant::now())),
    };
    if !database.path.is_empty()
        && let Err(e) = database.load(&mut database.read.guard().0)
    {
        monitoring::capture_error("country lookup is off", &e);
    }
    database
});

/// The country a trusted proxy names in GEOIP_COUNTRY_HEADER, else the one GEOIP_DB_PATH has for the address.
pub fn country<'a>(header: impl Fn(&str) -> &'a str, ip: IpAddr) -> String {
    static NAME: LazyLock<String> = LazyLock::new(|| {
        env::var("GEOIP_COUNTRY_HEADER")
            .unwrap_or_default()
            .trim()
            .to_owned()
    });
    let known = |code: &str| {
        let code = code.trim().to_ascii_uppercase();
        let letters = code.len() == 2 && code.bytes().all(|b| b.is_ascii_uppercase());
        (letters && code != "XX").then_some(code)
    };
    let named = if NAME.is_empty() {
        None
    } else {
        known(header(&NAME))
    };
    named
        .or_else(|| known(&COUNTRIES.country(ip)?))
        .unwrap_or_default()
}

/// Reads the database now instead of with the first request.
pub(super) fn load() {
    LazyLock::force(&COUNTRIES);
}
