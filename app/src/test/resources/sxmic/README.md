# sXmic protocol test vectors

`test-vectors.json` is an unmodified copy of `webapp/protocol/test-vectors.json` from the sXmic repo at commit
`d6dfe5a6d6cd8589f7b514422697bd81d5acd8f2` (the file itself last changed in `69859c0`). The values are invented
examples from sXmic's `PROTOCOL.md`; they are not secrets.

`SxmicProtocolVectorsTest` reproduces every vector the phone's typed-code route and heartbeat use, byte for byte.
When sXmic changes the protocol, copy the new file over this one, update the commit above, and run the unit tests.
