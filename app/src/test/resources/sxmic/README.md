# sXmic protocol test vectors

`test-vectors.json` is an unmodified copy of `webapp/protocol/test-vectors.json` from the sXmic repo's `webapp`
branch: the uncommitted working tree after commit `74a9d2e`, with the `metadata` request kind, the held ping, the
covers sent as stored, `cover_id` in the reservation and the `fields` subset example (SHA-256 of the file
`2d462b6424e5b5c05a5c38cddac2720530a7fb9a7c188c43e7d273ac1920fc69`).
Replace this note with the sXmic commit once it is committed. The values are invented examples from sXmic's
`PROTOCOL.md`; they are not secrets.

`SxmicProtocolVectorsTest` reproduces every vector the phone's typed-code route and heartbeat use, byte for byte;
`SxmicSyncVectorsTest` covers the sync part (song IDs, vector messages, reconciliation, the `examples` and every
`error_<code>` example); `SxmicMetadataVectorsTest` and `SxmicCoverVectorsTest` cover the library information
(truncation, the reservation split, the chunks byte for byte, the `fields` subset) and its covers (the phone's cover rule).
When sXmic changes the protocol, copy the new file over this one, update the commit above, and run the unit tests.
