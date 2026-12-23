package com.tracewayapp.traceway.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.net.HttpClient;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ObjectStoreTest {
    @TempDir
    Path dir;

    @Test
    void storesFilesUnderTheBase() throws Exception {
        LocalStore store = new LocalStore(dir.resolve("a/b").toString());
        store.write("x/y.png", new byte[] {1, 2});
        store.write("x/y.png", new byte[] {3});
        assertArrayEquals(new byte[] {3}, store.read("x/y.png"));
        store.delete("x/y.png");
        store.delete("x/y.png");
        assertThrows(ObjectStore.NotFoundException.class, () -> store.read("x/y.png"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/etc/passwd", "../x", "a/../../x", "a/../../b/x"})
    void refusesKeysThatEscape(String key) throws Exception {
        LocalStore store = new LocalStore(dir.toString());
        assertEquals("storage: key escapes base path: \"" + key + "\"",
                assertThrows(IOException.class, () -> store.read(key)).getMessage());
    }

    /** The GET Object example of the AWS documentation. */
    @Test
    void signsLikeAws() throws Exception {
        HttpClient.Request r = HttpClient.Request.of("GET", "https://examplebucket.s3.amazonaws.com/test.txt", null);
        r.headers().set("Range", "bytes=0-9");
        AwsSignature.sign(r, new AwsCredentials.Key("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "", null),
                "us-east-1", Instant.parse("2013-05-24T00:00:00Z"));
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, "
                + "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", r.headers().get("Authorization"));
    }

    @Test
    void readsProfiles() {
        String text = "[default]\naws_access_key_id = A\n# x=y\n[profile prod]\naws_access_key_id=B\naws_secret_access_key = c=d\n";
        assertEquals("A", AwsCredentials.section(text, "default").get("aws_access_key_id"));
        assertEquals("c=d", AwsCredentials.section(text, "prod").get("aws_secret_access_key"));
    }
}
