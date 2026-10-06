# Firmware round-three runtime validation

## Executed outcome

The lead compiled both actual host tests after the round-3.1 compiler fixes using C++11, Wall, Wextra and Werror.
Both compilation commands exited zero.
Both runtime commands exited one.
The tested firmware remains in its isolated lease and is not integrated or deployed.

## Merge/blob failures

Five assertions fail: healthy blob decode, coordinate round trip, version/presence round trip, clear decode and empty clear context.
Earlier typed parsing, strict metadata, timezone injection rejection and null boolean tests pass in this run.

## Persistence failures

The persistence binary reports 41 checks with 15 failures.
Healthy save/readback, coordinates, version, reboot, damaged-known recovery, legacy migration, canonical clear and interrupted-first-write retry fail.
These failures block truthful ACK and durable revocation acceptance.
Compilation success does not establish persistence correctness.

## Next bounded diagnosis

The firmware builder resumed to construct an encoder/decoder boundary spike using the same input with independent literal layout constraints.
It must compare actual encoded length, declared payload length, flags, CRC offsets and decoder rejection before another repair.
No host runtime PASS, production Arduino build, Android version gate or physical flash is claimed.
