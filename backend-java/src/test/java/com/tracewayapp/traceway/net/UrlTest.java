package com.tracewayapp.traceway.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Expected values come from Go 1.27's net/url and golang.org/x/net/idna. */
class UrlTest {
    @ParameterizedTest
    @ValueSource(strings = {
        "http://www.google.com/", "http://www.google.com/file%20one%26two", "ftp://webmaster@www.google.com/",
        "http://user:p%40ss@host:81/a%2Fb?q=1#frag%20x", "mailto:/webmaster@golang.org", "mailto:webmaster@golang.org",
        "http://[2b01:e34:ef40:7730:8e70:5aff:fefe:edac]:8080/foo", "http://[fe80::1%25en0]:8080/", "a/b/c",
        "http://b%C3%BCcher.example/", "http://host/?", "//foo", "/foo?query=http://bad", "magnet:?xt=urn:btih:c"})
    void rendersWhatItParsed(String raw) throws Exception {
        assertEquals(raw, Url.parse(raw).toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "http://a b.com/|parse \"http://a b.com/\": invalid character \" \" in host name",
        "http://h:port/|parse \"http://h:port/\": invalid port \":port\" after host",
        "http://a:1:2/|parse \"http://a:1:2/\": invalid port \":1:2\" after host",
        "http://[::1/|parse \"http://[::1/\": missing ']' in host",
        "http://[192.0.2.1]/|parse \"http://[192.0.2.1]/\": invalid IP-literal",
        ":foo|parse \":foo\": missing protocol scheme",
        "http://h/%zz|parse \"http://h/%zz\": invalid URL escape \"%zz\"",
        "1a:b|parse \"1a:b\": first path segment in URL cannot contain colon",
        "http://us er@h/|parse \"http://us er@h/\": net/url: invalid userinfo"})
    void reportsWhatGoReports(String raw, String error) {
        assertEquals(error, assertThrows(Url.ParseException.class, () -> Url.parse(raw)).getMessage());
    }

    @ParameterizedTest
    @CsvSource({
        "http://foo.com/bar?a=b,../quux/dotdot/../tail,http://foo.com/quux/tail", "http://foo.com/bar/baz,quux,http://foo.com/bar/quux",
        "http://foo.com/bar,//bar.com/quux,http://bar.com/quux", "http://foo.com/bar?a=b,#frag,http://foo.com/bar?a=b#frag",
        "http://foo.com/a/b/c/d,../../..,http://foo.com/", "http://foo.com/bar,mailto:foo@google.com,mailto:foo@google.com",
        "http://foo.com/foo,.,http://foo.com/", "http://a/b/c/d;p?q,?y,http://a/b/c/d;p?y"})
    void resolvesReferences(String base, String ref, String want) throws Exception {
        assertEquals(want, Url.parse(base).resolve(ref).toString());
    }

    @Test
    void hidesPasswords() throws Exception {
        assertEquals("http://user:***@h/", Url.parse("http://user:secret@h/").withoutPassword());
        assertEquals("http://h/x", Url.parse("http://user:secret@h/x").withoutUser());
    }

    @Test
    void convertsInternationalNames() {
        assertEquals("xn--bcher-kva.example", Idna.toAscii("BÜCHER.example"));
        assertEquals("xn--4xa.example", Idna.toAscii("σ.example"));
        assertEquals("xn--3xa.example", Idna.toAscii("ς.example"));
        assertEquals("xn--strae-oqa.de", Idna.toAscii("straße.de"));
        assertEquals("xn--fiqs8s.example", Idna.toAscii("中国。example"));
        assertEquals("xn--n3h.net", Idna.toAscii("☃.net"));
        assertEquals("xn--4dbrk0ce.example", Idna.toAscii("ישראל.example"));
        assertEquals("under_score", Idna.toAscii("under_score"));
        assertNull(Idna.toAscii("-bücher.example"));
        assertNull(Idna.toAscii("bü_cher.example"));
        assertNull(Idna.toAscii("　"));
        assertNull(Idna.toAscii("aישר.example"));
    }
}
