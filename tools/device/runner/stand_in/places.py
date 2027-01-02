# SPDX-License-Identifier: AGPL-3.0-or-later
"""The names and addresses that every part of the stand-in uses."""

PACKAGE = "dev.muntedcrocodile.filexplorer"
LOCAL = "/storage/emulated/0"
HOME = f"/data/user/0/{PACKAGE}/files/home"
TREE, STORAGE = "content://com.android.externalstorage.documents/tree/", "primary%3A"
PLACES = {"Shared storage": LOCAL, "Downloads": f"{LOCAL}/Download", "Filesystem root": "/", "App home (shell home)": HOME}
ZEROS = "0" * 36            # instead of the number in a hidden file's name
