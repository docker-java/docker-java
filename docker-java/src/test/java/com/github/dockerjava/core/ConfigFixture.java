package com.github.dockerjava.core;

import java.io.File;
import java.util.Collections;
import java.util.Properties;

/**
 * Supplies the home directory without changing JVM properties or reading the caller's environment.
 */
public final class ConfigFixture {

    private ConfigFixture() {
    }

    public static DefaultDockerClientConfig.Builder builder(File home) {
        Properties properties = new Properties();
        properties.setProperty("user.home", home.getAbsolutePath());
        properties.setProperty("user.name", "test-user");
        return DefaultDockerClientConfig.createDefaultConfigBuilder(Collections.emptyMap(), properties);
    }
}
