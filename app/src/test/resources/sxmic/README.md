# sXmic protocol test vectors

`test-vectors.json` is an unmodified copy of `webapp/protocol/test-vectors.json` from the sXmic repo's `webapp`
branch: the uncommitted working tree after commit `fcee48e`, with the `metadata` request kind, the held ping, the
covers sent as stored, `cover_id` and `spotify_plays` in the fields, the `fields` subset example, the delivered
plays (`history`, `history_undo`), the library check (`library_check`, the library fingerprints), the computer's name
(`computer_name`), `DELETE /sync/v1/client`, the covers the PC still needs (`needed_covers`), paused computing
(`compute_paused`), the announcement on the network (`announcement`), the transactions (`transaction`,
`accepted_by`), a cancel by the phone (`request_cancel`), the second tries, which the phone never sees, and the plays of
all three services with their results per song (`history_services`) (SHA-256 of the file
`5d147cfdda0a1af8154a3e9934f0540617cd729bfdfde2ebb91582c1f27a780a`).
Replace this note with the sXmic commit once it is committed. The values are invented examples from sXmic's
`PROTOCOL.md`; they are not secrets.

`SxmicProtocolVectorsTest` reproduces every vector that pairing and the heartbeat use, byte for byte, and reads the
announcement;
`SxmicSyncVectorsTest` covers the sync part (song IDs, vector messages, reconciliation, the `examples` and every
`error_<code>` example); `SxmicMetadataVectorsTest` and `SxmicCoverVectorsTest` cover the library information
(truncation, the reservation split, the chunks byte for byte, the `fields` subset) and its covers (the phone's cover rule);
`SxmicHistoryVectorsTest` covers delivered plays (the canonical lines and hashes, the chunks, every row check, the
receipts, the keys of the three services) and `SxmicPlaysFixture` delivers the `history_services` example.
When sXmic changes the protocol, copy the new file over this one, update the commit above, and run the unit tests.
