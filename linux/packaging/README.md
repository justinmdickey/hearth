# The package and its signature

`PKGBUILD` builds the Arch package from this checkout. It holds the app, and
`/usr/lib/hearth/hearth-install` with its polkit action (`dev.dickey.hearth.install.policy`): the
small program that installs an update as root, after it checked the signature itself.

A release has three files:

| File | What it is |
| --- | --- |
| `hearth-<version>-1-x86_64.pkg.tar.zst` | the package |
| the same name and `.sha256` | one line: the package's sha256 and its name |
| the same name and `.sha256.sig` | the Ed25519 signature of that line, 64 bytes |

The app offers a release only when the signature is right, and the installer checks it once more.
Until there is a key, no release can be made and the app says that updates are not set up.

A package from CI that is not a release is a test build, `hearth-<version>test<number>-1-…`. It is
never signed and never offered. Install it by hand; the first signed release after it is offered as usual.
Over a package that already calls itself `<version>-1`, pacman says "downgrading" once: that is right.

## The first release, from start to end

Once, on your own computer, in any shell. The private key never goes into the repository, a chat or a CI log.

1. **Make the key**, in a folder that is not a checkout. Only you can read the file:

   ```sh
   openssl genpkey -algorithm ed25519 -out hearth-linux-signing.pem
   ```

2. **Keep it**: save the content of `hearth-linux-signing.pem` in your password manager. GitHub never
   shows a secret again, so this is the only copy.

3. **Give it to the release job**, as the repository's secret, print its public half, and delete the file:

   ```sh
   gh secret set HEARTH_LINUX_SIGNING_KEY --repo justinmdickey/hearth < hearth-linux-signing.pem
   openssl pkey -in hearth-linux-signing.pem -pubout -outform DER | tail -c 32 | od -An -v -tx1 | tr -d ' \n'; echo
   rm hearth-linux-signing.pem
   ```

   The second line prints the public half, 64 letters and digits. Copy it for step 4.

4. **Put the public half into the app**: between the quotes of `PUBLIC_KEY` in
   `linux/installer/src/key.rs`. It is public. Commit and push it, and wait until CI is green.

5. **Tag that commit.** The tag is `linux-v` and the version in `linux/Cargo.toml`, and its message is the
   release notes:

   ```sh
   git tag -a linux-v0.1.0 -m "What is new, in a few lines"
   git push origin linux-v0.1.0
   ```

   The job stops at its first step when the secret is missing or is not the other half of `PUBLIC_KEY`,
   or when the tag is not the version.

6. **Install that release by hand**, this one time: `sudo pacman -U <package>`. A Hearth from before
   step 4 has no key and cannot update itself. From then on Settings > Update does it.

To see an update work before anyone relies on it, install the test package from step 4's CI run by hand
instead. It has the key already, so it finds the release of step 5 by itself.

For every later release: raise `version` in `linux/Cargo.toml`, commit, and do step 5.

## If the key is lost or somebody else may have it

Make a new one with steps 1 to 4. Every installed Hearth still trusts the old key and will not
take packages signed with the new one, so install the next package by hand on each computer. If
somebody else may have the old key, do that soon, and do not press Update before.
