# sXmic protocol test vectors

`test-vectors.json` is an unmodified copy of `webapp/protocol/test-vectors.json` from the sXmic repo's `webapp`
branch: the uncommitted working tree after commit `986930f`, with the `metadata` request kind, the held ping, the
covers sent as stored, `cover_id` and `spotify_plays` in the fields, the `fields` subset example, and the delivered
plays (`history`, `history_undo`) (SHA-256 of the file
`58e52a63349bafa0f20b5286099e217772097438483555fc02365b7ab35e15b5`).
Replace this note with the sXmic commit once it is committed. The values are invented examples from sXmic's
`PROTOCOL.md`; they are not secrets.

`SxmicProtocolVectorsTest` reproduces every vector the phone's typed-code route and heartbeat use, byte for byte;
`SxmicSyncVectorsTest` covers the sync part (song IDs, vector messages, reconciliation, the `examples` and every
`error_<code>` example); `SxmicMetadataVectorsTest` and `SxmicCoverVectorsTest` cover the library information
(truncation, the reservation split, the chunks byte for byte, the `fields` subset) and its covers (the phone's cover rule);
`SxmicHistoryVectorsTest` covers delivered plays (the canonical lines and hashes, the chunks, every row check, the
receipts).
When sXmic changes the protocol, copy the new file over this one, update the commit above, and run the unit tests.
