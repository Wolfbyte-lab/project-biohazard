# Third-Party Notices

This repository contains clean-room runtime, launcher, build tooling, and JIT glue code licensed under the MIT License (see `LICENSE`). It contains **no** copyrighted game binaries or game assets from *RE Engine (2019)* (all rights belong to their respective owners).

Building the Android APK fetches and links the following open-source third-party projects:

## Cranelift (`cranelift-codegen`, `cranelift-frontend`)
- **Project**: Bytecode Alliance / Wasmtime — <https://github.com/bytecodealliance/wasmtime>
- **License**: Apache License 2.0 with LLVM Exception
- **Usage**: On-device x86-64 → ARM64 / x86-64 code generation in the clean-room Lazy JIT (`jit/`).

## `iced-x86`
- **Project**: <https://github.com/icedland/iced>
- **License**: MIT License
- **Usage**: x86-64 instruction decoding in `jit/`.

## DXVK Native 1.9.2b
- **Project**: <https://github.com/Joshua-Ashton/dxvk-native> (upstream <https://github.com/doitsujin/dxvk>)
- **License**: zlib/libpng License
- **Usage**: Direct3D 11 & DXGI translation layer over Vulkan (with Android WSI in `gfx/dxvk/`).

## DXVK 1.10.3
- **Project**: <https://github.com/doitsujin/dxvk> (tag `v1.10.3`), with the native layer from DXVK Native above
- **License**: zlib/libpng License
- **Usage**: Optional switchable Direct3D 11 & DXGI translation backend (`libhp_dxvk_1103.so`, "1.10.3-async") with this project's async pipeline compilation.

## SDL3 (3.2.12)
- **Project**: <https://github.com/libsdl-org/SDL>
- **License**: zlib License
- **Usage**: Android Activity/window lifecycle, touch/mouse/gamepad input, and audio playback (`android/`).

## `libadrenotools`
- **Project**: <https://github.com/bylaws/libadrenotools>
- **License**: BSD-2-Clause License
- **Usage**: Custom Vulkan driver loading on Android (Auto-Turnip on Adreno 6xx and user-imported `.zip`/`.so` drivers).

## Mesa Turnip (Freedreno Vulkan Driver)
- **Project**: Mesa 3D (<https://gitlab.freedesktop.org/mesa/mesa>) / AdrenoToolsDrivers packaging
- **License**: MIT License
- **Usage**: Optional bundled open-source Vulkan driver for Qualcomm Adreno 6xx GPUs (`libvulkan_turnip.so`).

## Mesa PanVK (faux123 universal build, bundled default driver)
- **Project**: Mesa 3D (<https://gitlab.freedesktop.org/mesa/mesa>) PanVK driver, faux123 universal Android build `PanVK-faux123-universal-v2.0.0-rc17` (Mesa 26.3.0-devel per its `meta.json`; author faux123, vendor Mesa)
- **License**: MIT License (Mesa; the .adpkg itself ships no license file, so confirm before public redistribution)
- **Usage**: Bundled default Vulkan driver for Mali GPUs (`libvulkan_panfrost.so`, sha256 `4cca266d6dc5b6025128f28f15a2e34cc128f0234c997d354fa6bc32579c19a4`), stored as base64 asset parts (`assets/panvk_rc17.adpkg.zip.b64.part01..05`) and extracted on first use. Auto mode on Mali only, in the chain user-imported driver > bundled PanVK > System driver: it is the default when no imported driver exists and the fallback when an imported driver fails to load/probe; explicit system/Turnip/custom selections never use it.

## `stb_vorbis` / `stb`
- **Project**: <https://github.com/nothings/stb>
- **License**: MIT / Public Domain (Unlicense)
- **Usage**: Optional runtime utility headers.

## Game Trademarks & Copyright
All third-party engine and title trademarks belong to their respective owners. This is an independent, unofficial open-source compatibility project and is not affiliated with or endorsed by the original rights holders You must own a legal PC copy of the game (Steam DX11 non-RT branch) to supply the game files.
