package com.tracewayapp.traceway.services.setup;

import com.tracewayapp.traceway.dto.setup.SetupPlan;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SetupPlanRulesTest {
    private static SetupPlan plan(String projects) {
        return Json.decode("{\"projects\":[" + projects + "]}", SetupPlan.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null",
            "{\"name\":\"App\",\"framework\":\"laravel-x\"}",
            "{\"name\":\"App\",\"framework\":\"react\"},{\"name\":\"App\",\"framework\":\"svelte\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envVar\":\"1BAD\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envFormat\":\"base64\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envFile\":\".env\"}",
            "{\"name\":\"App\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"T\",\"uploadTokenEnvVar\":\"VITE_T\"}",
            "{\"name\":\"A\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"T\"},{\"name\":\"B\",\"framework\":\"react\",\"envFile\":\"./.env\",\"envVar\":\"T\"}"})
    void refuses(String projects) {
        SetupPlan plan = plan(projects);
        assertEquals(422, assertThrows(ApiException.class, () -> SetupPlanRules.checked(plan)).status());
    }

    @Test
    void refusesAPlanWithoutProjects() {
        assertThrows(ApiException.class, () -> SetupPlanRules.checked(new SetupPlan(null)));
    }

    @Test
    void projectsMayShareTheirServerUrl() {
        SetupPlan plan = plan("{\"name\":\"A\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"A_TOKEN\",\"urlEnvVar\":\"URL\"},"
                + "{\"name\":\"B\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"B_TOKEN\",\"urlEnvVar\":\"URL\"}");
        assertEquals(plan, SetupPlanRules.checked(plan));
    }

    @Test
    void trimsNamesAndDeploymentTexts() {
        SetupPlan plan = SetupPlanRules.checked(plan("{\"name\":\" App \",\"framework\":\"react\",\"envFile\":\".env\","
                + "\"envVar\":\"VITE_TRACEWAY_TOKEN\",\"deployment\":{\"platform\":\" Fly \",\"instructions\":\" run \"}}"));
        assertEquals("{\"projects\":[{\"name\":\"App\",\"framework\":\"react\",\"envFile\":\".env\",\"envVar\":\"VITE_TRACEWAY_TOKEN\","
                + "\"deployment\":{\"platform\":\"Fly\",\"instructions\":\"run\"}}]}", Json.encodeString(plan));
    }
}
