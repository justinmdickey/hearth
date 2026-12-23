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

## Making the key (once)

Do this on your own computer. The private key never goes into the repository, a chat or a CI log.

1. Make the key, in a folder that is not a checkout:

   ```sh
   (umask 077; openssl genpkey -algorithm ed25519 -out hearth-linux-signing.pem)
   ```

2. Print its public half, 64 letters and digits:

   ```sh
   openssl pkey -in hearth-linux-signing.pem -pubout -outform DER | tail -c 32 | od -An -v -tx1 | tr -d ' \n'; echo
   ```

3. Put that line between the quotes of `PUBLIC_KEY` in `linux/installer/src/key.rs`, and commit it.
   It is public.

4. Give the private key to the release job, as the repository's secret:

   ```sh
   gh secret set HEARTH_LINUX_SIGNING_KEY --repo justinmdickey/hearth < hearth-linux-signing.pem
   ```

5. Keep `hearth-linux-signing.pem` in your password manager, and delete the file. GitHub never shows
   a secret again: without a copy of your own, the key is gone when the secret is.

The next `linux-v<version>` tag signs with it. The release job stops at its first step when the
secret is missing or does not belong to `PUBLIC_KEY`.

A Hearth from before step 3 has no key, so it cannot update itself: install the first signed package by
hand (`sudo pacman -U <package>`). From then on Settings does it.

## If the key is lost or somebody else may have it

Make a new one with the same steps. Every installed Hearth still trusts the old key and will not
take packages signed with the new one, so install the next package by hand on each computer. If
somebody else may have the old key, do that soon, and do not press Update before.
