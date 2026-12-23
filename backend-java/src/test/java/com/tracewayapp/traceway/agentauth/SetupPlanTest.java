package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.json.GoJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SetupPlanTest {
    private static SetupPlan plan(String projects) throws Exception {
        return GoJson.decode("{\"projects\":[" + projects + "]}", SetupPlan.class);
    }

    /** {@code TestSubmitPlanValidation}, and the file-key rules. */
    @ParameterizedTest
    @ValueSource(strings = {"",
            "{\"name\":\"App\",\"framework\":\"laravel-x\"}",
            "{\"name\":\"App\",\"framework\":\"react\"},{\"name\":\"App\",\"framework\":\"svelte\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envVar\":\"1BAD\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envFormat\":\"base64\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envFile\":\".env\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"T\",\"uploadTokenEnvVar\":\"VITE_T\"}",
            "{\"name\":\"A\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"T\"},{\"name\":\"B\",\"framework\":\"react\",\"envFile\":\"./.env\",\"envVar\":\"T\"}"})
    void refuses(String projects) throws Exception {
        SetupPlan plan = plan(projects);
        assertThrows(SetupPlan.InvalidPlanException.class, plan::normalized);
    }

    @Test
    void trimsNamesAndDeploymentTexts() throws Exception {
        SetupPlan plan = plan("{\"name\":\" App \",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"VITE_TRACEWAY_TOKEN\","
                + "\"deployment\":{\"platform\":\" Fly \",\"instructions\":\" run \"}}").normalized();
        assertEquals("{\"projects\":[{\"name\":\"App\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"VITE_TRACEWAY_TOKEN\","
                + "\"deployment\":{\"platform\":\"Fly\",\"instructions\":\"run\"}}]}", GoJson.encodeString(plan));
    }

    @Test
    void rejectReasonIsReadLeniently() {
        assertEquals("", reason(""));
        assertEquals("", reason("[1]"));
        assertEquals("", reason("{\"reason\":\"no\""));
        assertEquals("no", reason("{\"x\":{\"reason\":\"deep\"},\"reason\":\"no\"} trailing"));
        assertEquals("yes", reason("{\"reason\":5,\"Reason\":\"yes\"}"));
    }

    private static String reason(String body) {
        return SetupController.rejectReason(body.getBytes(StandardCharsets.UTF_8));
    }
}
