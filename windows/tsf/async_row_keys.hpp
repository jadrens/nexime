#pragma once

#include "common/protocol.hpp"

namespace nexime::tsf {

inline bool is_async_row_key(const proto::KeyEventRequest &req, bool visible, int cursor) {
    if (!visible || (req.states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER))) return false;
    if (req.sym == proto::SYM_DOWN || req.sym == proto::SYM_ESCAPE) return true;
    if (cursor < 0) return false;
    if (req.sym == proto::SYM_UP || req.sym == proto::SYM_LEFT || req.sym == proto::SYM_RIGHT) return true;
    if (req.states & proto::MOD_SHIFT) return false;
    return req.sym == proto::SYM_SPACE || req.sym == proto::SYM_KP_SPACE ||
           req.sym == proto::SYM_RETURN || req.sym == proto::SYM_KP_ENTER ||
           (req.sym >= '0' && req.sym <= '9') ||
           (req.sym >= proto::SYM_KP_0 && req.sym <= proto::SYM_KP_9);
}

} // namespace nexime::tsf
