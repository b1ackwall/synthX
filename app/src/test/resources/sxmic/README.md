# sXmic protocol test vectors

`test-vectors.json` is an unmodified copy of `webapp/protocol/test-vectors.json` from the sXmic repo at commit
`83bab3a6ee42be6336c8988e2455a837e12bf7c5` (the file itself last changed in that commit). The values are invented
examples from sXmic's `PROTOCOL.md`; they are not secrets.

`SxmicProtocolVectorsTest` reproduces every vector the phone's typed-code route and heartbeat use, byte for byte;
`SxmicSyncVectorsTest` covers the sync part (song IDs, vector messages, manifest chunking, reconciliation, the
`examples` and every `error_<code>` example).
When sXmic changes the protocol, copy the new file over this one, update the commit above, and run the unit tests.
