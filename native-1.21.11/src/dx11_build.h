// Build identity shared by the native DLL and the Java jar.
//
// Dx11Native.nativeBuildId() returns this literal and verifyAbi() compares it
// with BuildInfo.NATIVE_ID.  Keep the two in sync; a mismatch refuses to run
// instead of loading an older native upload path against newer Java code.
#pragma once

#define DX11_NATIVE_BUILD_ID "1.21.11-r61-2026-12-21"
