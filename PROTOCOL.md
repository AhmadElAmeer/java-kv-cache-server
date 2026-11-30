# Wire protocol

A text protocol over TCP, in the spirit of memcached's: request and reply lines end in CRLF, and values travel as a length-prefixed block of raw bytes, so they can contain anything, including CRLF.

## Requests

```
line     = verb *(SP arg) CRLF               ; at most 1024 bytes before CRLF
key      = 1*250 printable ASCII (0x21-0x7E)  ; no spaces or control characters
number   = 1*18 DIGIT                         ; non-negative, so it can't overflow
delta    = ["-"] number
```

| Request | Reply |
|---|---|
| `PING` | `PONG` |
| `GET key` | `VALUE <bytes> <version>` CRLF *data* CRLF, or `NOT_FOUND` |
| `SET key ttl_ms bytes` CRLF *data* CRLF | `OK <version>` |
| `CAS key version ttl_ms bytes` CRLF *data* CRLF | `OK <version>`, `CONFLICT` or `NOT_FOUND` |
| `DEL key` | `DELETED` or `NOT_FOUND` |
| `EXPIRE key ttl_ms` | `OK` or `NOT_FOUND`; `ttl_ms = 0` removes the expiry |
| `TTL key` | `TTL <ms>` (`-1` = never expires) or `NOT_FOUND` |
| `INCR key delta` | `INT <new value>`; a missing key counts as 0 |
| `STATS` | `STATS name=value ...` on one line |
| `QUIT` | `BYE`, then the server closes the connection |

Verbs are case-insensitive. `ttl_ms = 0` means no expiry. Every write gives the key a new `version`, and `CAS` succeeds only if the version is unchanged since you read it.

## Errors

Every error is a single line `ERR <message>`. What happens next depends on whether the server still knows where the next request starts:

| Kind | Examples | After the reply |
|---|---|---|
| Recoverable | unknown command, wrong argument count (except SET/CAS), bad key, bad number in GET/EXPIRE/INCR, value not an integer, integer overflow, entry larger than the cache | the connection stays open |
| Fatal (framing lost) | a line over 1024 bytes, LF without CR, a bad count or number in a SET/CAS header, data longer than the value limit (1 MiB by default), data not followed by CRLF | the server closes the connection |

The SET and CAS headers are the dividing line. Until the byte count has been read, the server can't know how much data follows, so a mistake there is fatal. Once the data has been read, a bad key is recoverable.

## Pipelining

Clients may send many requests without waiting. Replies come back in request order, and the server flushes its output only when no further request is already waiting in its input buffer.

## Limits

- Maximum value: 1 MiB by default.
- Maximum connections: 1024 by default. Beyond that, a client gets `ERR server busy` and is disconnected.
- Idle timeout: 5 minutes by default.
