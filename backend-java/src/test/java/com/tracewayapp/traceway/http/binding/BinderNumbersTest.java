package com.tracewayapp.traceway.http.binding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.util.Pagination;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Go reads a number into 64 bits unless the field says otherwise. The messages are the Go server's. */
class BinderNumbersTest {
    record Ids(int id, Integer optional, List<Integer> all) {}

    record ListRequest(Pagination.Body pagination) {}

    record SizedRequest(@IntSize(IntSize.Type.INT32) Integer kind, @IntSize(IntSize.Type.UINT8) int severity,
                        @IntSize(IntSize.Type.UINT32) long offset) {}

    @GoType("controllers.request")
    record Renamed(int id) {}

    private static <T> T bind(String json, Class<T> type) throws Binder.BindException {
        return Binder.bindJson(json.getBytes(StandardCharsets.UTF_8), type);
    }

    private static String failure(String json, Class<?> type) {
        return assertThrows(Binder.BindException.class, () -> bind(json, type)).getMessage();
    }

    @Test
    void aNumberPast32BitsIsTheNearestInt() throws Exception {
        assertEquals(new Ids(Integer.MAX_VALUE, Integer.MIN_VALUE, List.of(Integer.MAX_VALUE, 7)),
                bind("{\"id\":3000000000,\"optional\":-3000000000,\"all\":[9223372036854775807,7]}", Ids.class));
        assertEquals(new Ids(0, null, null), bind("{\"id\":null,\"optional\":null}", Ids.class));
    }

    @Test
    void aPageKeepsItsNumber() throws Exception {
        Pagination.Body page = bind("{\"pagination\":{\"page\":3000000000,\"pageSize\":20}}", ListRequest.class).pagination();
        assertEquals(3000000000L, page.page());
        assertEquals(59999999980L, page.offset());
        assertEquals("Key: 'ListRequest.Pagination.PageSize' Error:Field validation for 'PageSize' failed on the 'max' tag",
                failure("{\"pagination\":{\"page\":1,\"pageSize\":3000000000}}", ListRequest.class));
        assertEquals("json: cannot unmarshal number 9223372036854775808 into Go struct field ListRequest.pagination.page of type int",
                failure("{\"pagination\":{\"page\":9223372036854775808,\"pageSize\":20}}", ListRequest.class));
    }

    @ParameterizedTest
    @CsvSource({"kind, 3000000000, int32", "kind, -2147483649, int32", "severity, 256, uint8", "severity, -1, uint8",
            "offset, 4294967296, uint32"})
    void aNarrowFieldRefusesWhatDoesNotFit(String field, String number, String type) {
        assertEquals("json: cannot unmarshal number " + number + " into Go struct field SizedRequest." + field + " of type " + type,
                failure("{\"" + field + "\":" + number + "}", SizedRequest.class));
    }

    @Test
    void namesTheStructTheGoServerDecodesInto() throws Exception {
        assertEquals("json: cannot unmarshal string into Go struct field request.id of type int", failure("{\"id\":\"7\"}", Renamed.class));
        assertEquals(new SizedRequest(5, 255, 4294967295L), bind("{\"kind\":5,\"severity\":255,\"offset\":4294967295}", SizedRequest.class));
    }
}
