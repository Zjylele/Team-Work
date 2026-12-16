package com.teamwork.backend.agent;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ModelMasterKeyTest {
    @Test void persistsWithoutReplacingExistingKey(@TempDir Path directory) throws Exception {
        String first = new ModelMasterKey("", directory.toString()).value();
        assertTrue(Base64.getDecoder().decode(first).length == 32);
        assertTrue(first.equals(new ModelMasterKey("", directory.toString()).value()));
        assertTrue("override".equals(new ModelMasterKey("override",directory.toString()).value()));
        assertTrue(Files.isRegularFile(directory.resolve("model-master.key")));
    }
}
