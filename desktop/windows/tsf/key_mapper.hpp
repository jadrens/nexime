#pragma once

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#ifdef MOD_ALT
#undef MOD_ALT
#endif

#include <cstdint>

#include "common/protocol.hpp"

namespace nexime::tsf {

// Returns true if the virtual key is any Shift key (VK_SHIFT, VK_LSHIFT, VK_RSHIFT).
bool is_shift_vk(WPARAM vk);

// Returns true if the virtual key is a non-character modifier/lock key.
bool is_modifier_vk(WPARAM vk);

// Computes the Fcitx5-compatible modifier bitmask from a 256-byte GetKeyboardState array.
uint32_t compute_modifier_states(const BYTE kbd_state[256]);

// Maps a Win32 key event with an explicit keyboard state array into a KeyEventRequest
// (populates sym, key, states, is_release).
void map_win32_key_with_state(
    WPARAM vk,
    LPARAM lParam,
    bool is_release,
    const BYTE kbd_state[256],
    proto::KeyEventRequest &out_req);

// Maps a Win32 key event using GetKeyboardState into a KeyEventRequest.
proto::KeyEventRequest map_win32_key(WPARAM vk, LPARAM lParam, bool is_release);

} // namespace nexime::tsf
