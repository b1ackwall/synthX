# sXmic protocol test vectors

`test-vectors.json` is an unmodified copy of `webapp/protocol/test-vectors.json` from the sXmic repo's `webapp`
branch: the uncommitted working tree after commit `23b19efb4d83cf413bb6688ad18ed5a43b43a2f9`, with the covers of the
song information (SHA-256 of the file `77f077fb322e0894d4fb18a90339d01fff96890c37caffda308c47d4fbb75f56`). Replace
this note with the sXmic commit once it is committed. The values are invented
examples from sXmic's `PROTOCOL.md`; they are not secrets.

`SxmicProtocolVectorsTest` reproduces every vector the phone's typed-code route and heartbeat use, byte for byte;
`SxmicSyncVectorsTest` covers the sync part (song IDs, vector messages, manifest chunking, reconciliation, the
`examples` and every `error_<code>` example); `SxmicSongsVectorsTest` and `SxmicCoverVectorsTest` cover the song
information and its covers.
When sXmic changes the protocol, copy the new file over this one, update the commit above, and run the unit tests.
