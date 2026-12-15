#pragma once

#include <cstdint>

/** Rewrite CREATE_STREAM binder Parcel: preview Surface → dummy, start PC video decode. */
bool agent_redirect_create_stream_parcel(void* parcel);
/** Returns true if parcel looks like CREATE_STREAM and was rewritten. */
bool agent_try_redirect_create_stream_parcel(void* parcel, uint32_t transaction_code);
