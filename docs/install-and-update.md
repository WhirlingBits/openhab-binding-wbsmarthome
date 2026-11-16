# Installing and Updating the Binding

The WB Smarthome binding is not part of the official openHAB distribution. Every release is published on GitHub
together with an add-on store file (`addons.json`). openHAB reads this file through its *JSON 3rd Party Add-on
Service*.

- [For openHAB users](#for-openhab-users): install, update, roll back
- [For maintainers](#for-maintainers): publish a release

Checked with openHAB 5.2.4.

## For openHAB users

### Install

1. Open *Settings → System Settings → JSON 3rd Party Add-on Service*. In the German UI it is called
   *JSON Drittanbieter Add-Ons*.
2. Enter this address in the field **URLs** and save:

   ```
   https://github.com/WhirlingBits/openhab-binding-wbsmarthome/releases/latest/download/addons.json
   ```

   To use several stores, separate the addresses with `|`. Leave *Show Non-Stable Add-ons* off, because releases
   are marked as `stable`.
3. Open *Add-ons → Bindings*, search for **WB Smarthome** and click *Install*.

### Get notified about new versions

**openHAB does not announce updates of third-party add-ons and does not install them automatically.** An
installed add-on keeps showing the version it was installed with, even when the store already offers a newer one.

To get an e-mail for every new release: on GitHub, open the repository and choose *Watch → Custom → Releases*.

### Update

1. Wait until openHAB has read the store again. It does this at most every 15 minutes. To make it read the store
   at once, open the *JSON 3rd Party Add-on Service* settings and save them again.
2. Open *Add-ons → Bindings → WB Smarthome* and click *Uninstall*.
   Your Things, Items and their configuration are kept. While the binding is missing, the Things show that their
   handler is missing.
3. Reload the page and open *WB Smarthome* again. The page now shows the new version. Click *Install*.
4. After a few seconds the Things are back online:
   - Devices that are always on reconnect at once.
   - Battery powered devices reconnect at their next wake-up.

### Roll back to an earlier version

The store always offers only the newest release. To go back to an earlier version:

1. Uninstall the binding (*Add-ons → Bindings → WB Smarthome → Uninstall*).
2. Download the jar of the version you want from the
   [releases page](https://github.com/WhirlingBits/openhab-binding-wbsmarthome/releases).
3. Copy it to the `addons` folder of openHAB: `/usr/share/openhab/addons` for package installations,
   `/openhab/addons` in Docker.

To return to the store later, delete the jar from the `addons` folder and install the binding from the store
again.

> Use only one of the two ways at a time: the store or the `addons` folder. If the binding is installed both
> ways, the two copies conflict.

### Upgrading openHAB

Each release is built for one openHAB minor version, for example 5.2.x. The store offers it only to installations
of that version.

After an upgrade to a new minor version (for example 5.3), the binding is offered again only when a release for
that version exists. Check the releases page before you upgrade openHAB.

### Without the store

You can also copy the jar of a release to the `addons` folder. openHAB loads it at once, and replacing the file
updates the binding. Nothing is checked or downloaded automatically in this case either.

### Troubleshooting

| Problem | Cause / fix |
|---|---|
| *WB Smarthome* does not appear under *Add-ons → Bindings* | Check the URL. Save the settings again to make openHAB read the store at once. Check `openhab.log` for warnings of the JSON add-on service. |
| The binding is marked as incompatible | The release is built for another openHAB version (see [Upgrading openHAB](#upgrading-openhab)). |
| An old version is still shown after an update | The add-on was not uninstalled first. Uninstall it, reload the page and install it again. |
| Installation fails or the old version keeps running | The jar is probably also in the `addons` folder. Remove one of the two copies. |

## For maintainers

### What a release does

Pushing a tag `v<version>` starts the pipeline in `.gitlab-ci.yml`:

1. **build:** builds the jar with the tag as bundle version (`v1.2.0` → `1.2.0`) and runs the unit tests.
2. **release-github:**
   - pushes the tag to GitHub;
   - writes `addons.json` with `tools/make_store.py`;
   - creates the GitHub release with the jar and `addons.json` using `tools/github_release.py`.

The store URL `…/releases/latest/download/addons.json` always points to the newest GitHub release that is not a
pre-release. The compatible openHAB range in `addons.json` comes from the parent POM version: openhab-addons
`5.2.x` gives `[5.2.0;5.3.0)`.

### One-time setup

1. Create the public GitHub repository `WhirlingBits/openhab-binding-wbsmarthome`.
2. Create a fine-grained GitHub token for this repository with the permission *Contents: read and write*.
3. In GitLab, open *Settings → CI/CD → Variables* and add `GITHUB_TOKEN` with this token. Mark it as *masked* and
   *protected*.
   - If the repository has a different name, also set `GITHUB_REPO` (`owner/name`).
4. In GitLab, open *Settings → Repository → Protected tags* and protect `v*`. Protected variables are only passed
   to pipelines of protected tags.

### Publish a release

```bash
git tag v1.2.0
git push origin v1.2.0
```

Then check:

- The pipeline passed (*Build → Pipelines*).
- The GitHub release has the jar and `addons.json` attached.
- The store shows the new version:
  ```bash
  curl -sL https://github.com/WhirlingBits/openhab-binding-wbsmarthome/releases/latest/download/addons.json
  ```
- Optional: install the binding in a test instance as described in [Update](#update). `devenv/` contains an
  openHAB test instance and simulated devices.

Write the release notes on GitHub so users can see what changed and whether they need to do anything.

### A release is broken

The store always offers the newest release, so do not leave a broken release as the newest one.

- **Preferred:** publish a fixed release at once (for example `v1.2.1`). Users who already updated update again.
- **Otherwise:** on GitHub, delete the release or mark it as *pre-release*. `latest` then points to the previous
  release again. Users who already installed it can roll back as described in
  [Roll back to an earlier version](#roll-back-to-an-earlier-version).

### New openHAB minor version

1. Raise the parent version in `pom.xml` (for example `5.3.0`).
2. Build and test.
3. Tag a new release.

That release is offered only to the new openHAB version. Installations on the older version keep the release they
have and are offered nothing newer.
