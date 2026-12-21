package com.jonnathangarcia.conservationsync;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ProgramImportFingerprintTest {
    @Test
    void hashesKnownBytesAndDistinguishesExactFiles() throws IOException {
        byte[] abc = "abc".getBytes(StandardCharsets.UTF_8);
        assertThat(ProgramImportFingerprint.sha256(new ByteArrayInputStream(abc)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        byte[] csv = "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8);
        String first = ProgramImportFingerprint.sha256(new ByteArrayInputStream(csv));
        assertThat(ProgramImportFingerprint.sha256(new ByteArrayInputStream(csv))).isEqualTo(first);
        byte[] changed = "a,b\r\n1,2\r\n".getBytes(StandardCharsets.UTF_8);
        assertThat(ProgramImportFingerprint.sha256(new ByteArrayInputStream(changed))).isNotEqualTo(first);
    }

    @Test
    void hashesMoreThanOneBuffer() throws Exception {
        byte[] data = new byte[20000];
        Arrays.fill(data, (byte) 42);
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        assertThat(ProgramImportFingerprint.sha256(new ByteArrayInputStream(data))).isEqualTo(expected);
    }

    @Test
    void leavesStreamOpenAndPropagatesReadErrors() throws IOException {
        InputStream input = InputStream.nullInputStream();
        assertThat(ProgramImportFingerprint.sha256(input))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(input.read()).isEqualTo(-1);
        input.close();
        assertThatThrownBy(() -> ProgramImportFingerprint.sha256(input)).isInstanceOf(IOException.class);
    }
}
