//! `hearth-install <package>`: installs a signed, newer Hearth package. Started by the app as
//! `/usr/bin/pkexec /usr/lib/hearth/hearth-install <package>`; the rules are in the library.
//!
//! Ends with 0, or with 1 and one line on stderr. Nothing is read from the environment.

use std::ffi::OsString;
use std::io::Write;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Command, ExitCode, Stdio};

use hearth_install::{run, Key, Pacman};

struct Real;

fn pacman() -> Command {
    let mut c = Command::new("/usr/bin/pacman");
    c.env_clear().env("PATH", "/usr/bin").env("LC_ALL", "C.UTF-8").stdin(Stdio::null());
    c
}

fn asked(c: &mut Command, or: &str) -> Result<String, String> {
    let out = c.output().map_err(|_| "pacman could not be started.")?;
    if !out.status.success() {
        return Err(or.to_owned());
    }
    String::from_utf8(out.stdout).map_err(|_| or.to_owned())
}

impl Pacman for Real {
    fn of_file(&self, package: &Path) -> Result<String, String> {
        asked(pacman().args(["-Qp", "--"]).arg(package), "pacman cannot read the package.")
    }

    fn installed(&self) -> Result<String, String> {
        asked(pacman().args(["-Q", "--", "hearth"]), "Hearth was not installed as a package here.")
    }

    fn install(&self, package: &Path) -> Result<(), String> {
        // pacman has a group of its own and writes to a file, not to a pipe of ours: if the app
        // or this program ends halfway, it still finishes.
        let said = package.with_file_name("pacman.txt");
        let log = std::fs::File::create(&said).map_err(|_| "The update could not be started.")?;
        let status = pacman().args(["-U", "--noconfirm", "--"]).arg(package).stdout(Stdio::null()).stderr(log).process_group(0).status().map_err(|_| "pacman could not be started.")?;
        if status.success() {
            return Ok(());
        }
        let said = std::fs::read(said).unwrap_or_default();
        let said = String::from_utf8_lossy(&said);
        Err(said.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("pacman ended with an error.").trim().to_owned())
    }
}

fn main() -> ExitCode {
    rustix::process::umask(rustix::fs::Mode::from_raw_mode(0o022));
    let _ = std::env::set_current_dir("/");
    let args: Vec<OsString> = std::env::args_os().skip(1).collect();
    let work = format!("/run/hearth-install-{}", std::process::id());
    match run(Key::built_in().as_ref(), &args, Path::new(&work), &Real) {
        Ok(()) => ExitCode::SUCCESS,
        Err(why) => {
            let _ = writeln!(std::io::stderr(), "{why}");
            ExitCode::FAILURE
        }
    }
}
