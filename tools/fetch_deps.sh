#!/bin/sh
# Fetch the pinned third-party sources used by the build into third_party/ (never committed):
#   - dxvk-native (zlib, Direct3D 11 -> Vulkan) at tag native-1.9.2b
#   - DXVK 1.10.3 (zlib, doitsujin/dxvk tag v1.10.3) for the 1.10.3-async
#     backend; its native layer is grafted from dxvk-native by
#     gfx/dxvk/prepare_1103.py
#   - SDL 3.2.12 (zlib, Android window/input/gamepad/audio)
#   - libadrenotools (BSD-2-Clause, custom Vulkan driver loader)
#   - Mesa Turnip v26.0.0-R8 GMEM (MIT, Adreno 6xx/7xx Vulkan driver)
#   - PanVK faux123 universal v2.0.0 (MIT, Mali Vulkan driver; library
#     sha256 pinned below and verified after extraction)
#   - stb (public domain): stb_vorbis.c, needed by runtime/src/vorbis.c
#     (upstream only worked because the author's local third_party had it;
#     fetch_deps never fetched it, so a fresh build failed at 4/7)
#   - DXVK header submodules (see below): Vulkan-Headers + SPIRV-Headers +
#     mingw-directx-headers, populated at the pinned versions.
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TP=$ROOT/third_party

DXVK_REPO=https://github.com/Joshua-Ashton/dxvk-native.git
DXVK_TAG=native-1.9.2b

# A tracked absolute symlink (author's dev machine) dangles on any other
# machine and makes mkdir -p fail with "File exists"; drop non-directories.
if [ ! -d "$TP" ]; then rm -f "$TP"; fi
mkdir -p "$TP/dl"
cd "$TP"
get() { [ -s "$2" ] || curl -fsSL -o "$2" "$1"; }

if [ ! -d dxvk-native/.git ]; then
  git clone -q --depth 1 --branch "$DXVK_TAG" "$DXVK_REPO" dxvk-native
  echo "dxvk-native $DXVK_TAG"
fi

# dxvk-gplall has no release tag: GPLALL-master-2.6.9 is a moving branch, so
# pin the exact commit CI builds today (HEAD of the branch on 2026-12-10,
# verified with git ls-remote). A future upstream push must no silently
# change what the next clean build compiles.
DXVK_GPLALL_SHA=e9a8af02fa6412a4cd30d7abb7cc8c99c3c228b4
if [ ! -d dxvk-gplall/.git ]; then
  git clone -q https://github.com/Digger1955/dxvk-gplall.git dxvk-gplall
  git -C dxvk-gplall checkout -q "$DXVK_GPLALL_SHA"
  echo "dxvk-gplall $DXVK_GPLALL_SHA (was branch GPLALL-master-2.6.9)"
fi

# DXVK 1.10.3 upstream (doitsujin/dxvk): pin the exact commit the v1.10.3
# tag points at (tag object 57740c6ac9c62f3f26c4b5237d7edf3c40797941).
# Full clone (not --depth 1) so the pinned commit can be checked out.
# v1.10.3 has NO git submodules (no .gitmodules at that commit;
# include/vulkan and include/spirv are plain files in the tree), so there
# is nothing to populate and no raw-access-chains header gate for it.
DXVK_1103_SHA=e4fd5e9e8d335e8a2c0814829207cbd421f7e40e
if [ ! -d dxvk-1103/.git ]; then
  git clone -q https://github.com/doitsujin/dxvk.git dxvk-1103
  git -C dxvk-1103 checkout -q "$DXVK_1103_SHA"
  echo "dxvk 1.10.3 $DXVK_1103_SHA (tag v1.10.3)"
fi

# DXVK header submodules (run 6 failed at 4/7 without them): the DXVK clones
# above are shallow WITHOUT --recursive, so their include/vulkan
# (KhronosGroup/Vulkan-Headers), include/spirv (KhronosGroup/SPIRV-Headers)
# and include/native/directx (mingw-directx-headers) submodule dirs are
# EMPTY. The build then falls back to the NDK's old Vulkan headers, which
# lack VK_NV_raw_access_chains (needed by the 2.6.9 code:
# VkPhysicalDeviceRawAccessChainsFeaturesNV — in Vulkan-Headers since 1.3.280,
# Mar 2024), and <spirv/unified1/spirv.hpp> is missing entirely. Populate
# them at the pinned versions (libdisplay-info is NOT needed: the prepare
# scripts stub wsi_edid.cpp). dxvk-native has no submodules and needs none of
# this (its 1.9.2 code takes Vulkan from the NDK and its spirv_include.h does
# not use spirv.hpp). No DXVK 2.4.1 on this branch.
for d in dxvk-gplall; do
  if [ -d "$d/.git" ]; then
    git -C "$d" submodule update --init --depth 1 include/vulkan include/spirv include/native/directx
    echo "$d headers ready"
  fi
done
# Fail fast if the pinned headers still lack what the gplasync patch needs
# (a stale pin would otherwise fail cryptically at 4/7, 10 minutes later).
for d in dxvk-gplall; do
  grep -q "VkPhysicalDeviceRawAccessChainsFeaturesNV" "$d/include/vulkan/include/vulkan/vulkan_core.h" || { echo "error: $d Vulkan-Headers lack VK_NV_raw_access_chains"; exit 1; }
  [ -f "$d/include/spirv/include/spirv/unified1/spirv.hpp" ] || { echo "error: $d SPIRV-Headers missing spirv.hpp"; exit 1; }
done

[ -d SDL3-3.2.12 ] || {
  get https://github.com/libsdl-org/SDL/releases/download/release-3.2.12/SDL3-3.2.12.tar.gz dl/SDL3-3.2.12.tar.gz
  tar xzf dl/SDL3-3.2.12.tar.gz
}

# libadrenotools has no tag: pin the exact commit CI builds today (HEAD on
# 2026-12-10, verified with git ls-remote). Full clone (not --depth 1) so the
# pinned commit can be checked out, then submodules at the commit recorded
# by that checkout (lib/linkernsbypass). A future upstream push must no
# silently change what the next clean build compiles.
ADRENOTOOLS_SHA=8fae8ce254dfc1344527e05301e43f37dea2df80
if [ ! -f libadrenotools/CMakeLists.txt ]; then
  echo "fetch libadrenotools $ADRENOTOOLS_SHA"
  git clone -q https://github.com/bylaws/libadrenotools.git libadrenotools
  git -C libadrenotools checkout -q "$ADRENOTOOLS_SHA"
  git -C libadrenotools submodule update --init --recursive --depth 1
fi

if [ ! -f turnip/libvulkan_turnip.so ]; then
  echo "fetch Mesa Turnip v26.0.0-R8 GMEM"
  mkdir -p turnip
  TMPZIP=$(mktemp /tmp/turnip.XXXXXX.zip)
  if curl -fsSL -o "$TMPZIP" "https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v26.0.0-rc08/Turnip_v26.0.0_R8_Gmem.zip"; then
    python3 -c 'import zipfile, sys; z=zipfile.ZipFile(sys.argv[1]); n=[x for x in z.namelist() if x.endswith(".so")][0]; open(sys.argv[2],"wb").write(z.read(n))' "$TMPZIP" turnip/libvulkan_turnip.so
  else
    echo "warning: could not fetch Turnip ZIP; building without bundled Turnip"
  fi
  rm -f "$TMPZIP"
fi

# PanVK faux123 universal v2.0.0 (Mesa PanVK + faux123 patches, MIT licensed
# per the upstream repo README/LICENSE). Bundled so Mali phones run without a
# manual driver import; an imported driver still wins at runtime. The
# extracted library sha256 is pinned to the value published in the v2.0.0
# release notes and verified here -- a mismatch deletes the file and the
# build proceeds without the bundled driver (never ship unverified bytes).
PANVK_LIB_SHA256=31fdc15e5a8becd21e813bcd363eec4fcb50efc7f9df957149b696e72a6b15ba
# Verify the pinned sha256 whenever the library exists -- including a
# cached third_party from a previous run, which must never ship unverified
# just because it was already on disk. Returns 0 only on exact match.
panvk_sha256_ok() {
  [ -f panvk/libvulkan_panfrost.so ] || return 1
  GOT=$(python3 -c 'import hashlib, sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' panvk/libvulkan_panfrost.so 2>/dev/null) || GOT=""
  [ "$GOT" = "$PANVK_LIB_SHA256" ]
}
fetch_panvk() {
  echo "fetch PanVK faux123 universal v2.0.0"
  mkdir -p panvk
  TMPZIP=$(mktemp /tmp/panvk.XXXXXX.zip)
  if curl -fsSL -o "$TMPZIP" "https://github.com/faux123/panvk-faux123-driver-ace/releases/download/v2.0.0/panvk_faux123_universal_v2.0.0.adpkg.zip"; then
    python3 -c 'import zipfile, sys; z=zipfile.ZipFile(sys.argv[1]); n=[x for x in z.namelist() if x.endswith("libvulkan_panfrost.so")][0]; open(sys.argv[2],"wb").write(z.read(n))' "$TMPZIP" panvk/libvulkan_panfrost.so || rm -f panvk/libvulkan_panfrost.so
  else
    echo "warning: could not fetch PanVK ZIP; building without bundled PanVK"
  fi
  rm -f "$TMPZIP"
}
if [ -f panvk/libvulkan_panfrost.so ] && ! panvk_sha256_ok; then
  echo "warning: cached PanVK sha256 mismatch; deleting and refetching"
  rm -f panvk/libvulkan_panfrost.so
fi
if [ ! -f panvk/libvulkan_panfrost.so ]; then
  fetch_panvk
  if [ -f panvk/libvulkan_panfrost.so ] && ! panvk_sha256_ok; then
    echo "warning: PanVK sha256 mismatch; building without bundled PanVK"
    rm -f panvk/libvulkan_panfrost.so
  fi
fi

# stb has no tag: pin the exact commit CI builds today (HEAD on 2026-12-10,
# verified with git ls-remote; tarball download + extraction verified
# 2026-12-10: the archive contains stb_vorbis.c at its top level). Same
# get()+tar pattern already used for SDL3 above; no git checkout needed
# because stb has no submodules.
STB_SHA=6b5799bae8a1fe3792691ef4b72ae26434c3e799
if [ ! -f stb/stb_vorbis.c ]; then
  echo "fetch stb $STB_SHA (stb_vorbis.c)"
  get "https://codeload.github.com/nothings/stb/tar.gz/$STB_SHA" "dl/stb-$STB_SHA.tar.gz"
  mkdir -p stb
  tar xzf "dl/stb-$STB_SHA.tar.gz" --strip-components=1 -C stb
fi

echo "third_party ready"
