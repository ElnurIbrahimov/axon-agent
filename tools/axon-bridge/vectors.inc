/*
 * Golden vectors shared by axon_bridge.c --self-test and the JVM tests (BridgeFramesTest).
 * One entry per line; the JVM side reads them with a regex, so keep the exact shape.
 *
 * AXS(name, message_hex, sha256_hex)
 * AXV(name, key_hex, message_hex, hmac_sha256_hex)
 * AXF(name, type, id, payload_hex, frame_hex)
 */
AXS("sha256-abc", "616263", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
AXS("sha256-empty", "", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
AXV("rfc4231-1", "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b", "4869205468657265", "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7")
AXV("rfc4231-2", "4a656665", "7768617420646f2079612077616e7420666f72206e6f7468696e673f", "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843")
AXF("ping-7", 4, 7, "", "000000050400000007")
AXF("exit-3-code-2", 14, 3, "00000002", "000000090e0000000300000002")
