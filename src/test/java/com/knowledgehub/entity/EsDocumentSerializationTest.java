package com.knowledgehub.entity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsDocumentSerializationTest {

    @Test
    void serializesPermissionFlagToMappedPublicField() throws Exception {
        EsDocument document = new EsDocument(
                "id", "md5", 1, "content", new float[]{0.1f},
                "model", "user", "org", true);

        var json = new ObjectMapper().valueToTree(document);

        assertTrue(json.has("public"));
        assertTrue(json.path("public").asBoolean());
        assertFalse(json.has("isPublic"));
    }
}
