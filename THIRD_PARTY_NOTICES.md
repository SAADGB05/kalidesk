# Third-party components bundled in the APK

KaliDesk itself is licensed under GPL-3.0-or-later (see `LICENSE`).
The APK additionally bundles the following separate programs/libraries,
obtained from the official Termux package repository at build time
(`scripts/fetch-termux-proot.py`):

| Component | Source | License |
|---|---|---|
| `proot` 5.1.107.x (Termux build, with `--link2symlink`) | https://github.com/termux/proot | GPL-2.0-or-later |
| `loader` (proot helper) | same as proot | GPL-2.0-or-later |
| `libtalloc` 2.5.x | https://www.samba.org/ftp/talloc/ | LGPL-3.0-or-later (Apache-2.0 in newer releases) |
| `libandroid-shmem` 0.7 | https://github.com/termux/libandroid-shmem | Apache-2.0 / BSD-style |

Bundled JavaScript assets (`scripts/fetch-xterm.sh`):

| Component | Source | License |
|---|---|---|
| `@xterm/xterm` 6.0.0 | https://github.com/xtermjs/xterm.js | MIT |
| `@xterm/addon-fit` 0.11.0 | https://github.com/xtermjs/xterm.js | MIT |

The Kali Linux rootfs is **not** distributed with the APK; the user selects
their own archive downloaded from kali.org.

Source offer: the corresponding sources for the Termux-built binaries are
available at the links above (Termux build recipes:
https://github.com/termux/termux-packages/tree/master/packages/proot,
`/packages/libtalloc`, `/packages/libandroid-shmem`).
