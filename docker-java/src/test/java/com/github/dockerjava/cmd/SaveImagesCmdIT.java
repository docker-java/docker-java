package com.github.dockerjava.cmd;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.test.serdes.JSONTestHelper;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.io.IOUtils;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static com.github.dockerjava.core.DockerRule.DEFAULT_IMAGE;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.fail;

public class SaveImagesCmdIT extends CmdIT {
    public static final Logger LOG = LoggerFactory.getLogger(SaveImagesCmdIT.class);

    @Test
    public void saveNoImages() throws Exception {
        try (
            InputStream inputStream = dockerRule.getClient().saveImagesCmd().exec();
            InputStream image = IOUtils.toBufferedInputStream(inputStream)
        ){
            assertThat(image.read(), not(-1));
        }

    }

    @Test
    public void saveImagesWithNameAndTag() throws Exception {
        try (
            InputStream inputStream = dockerRule.getClient().saveImagesCmd().withImage("busybox", "latest").exec();
            InputStream image = IOUtils.toBufferedInputStream(inputStream)
        ) {
            assertThat(image.read(), not(-1));
        }

    }

    @Test
    public void saveImageByNameIncludesBothTags() throws Exception {
        DockerClient client = dockerRule.getClient();
        String repository = "docker-java-save-images-" + UUID.randomUUID();
        client.tagImageCmd(DEFAULT_IMAGE, repository, "first").exec();
        try {
            client.tagImageCmd(DEFAULT_IMAGE, repository, "second").exec();
            try (InputStream response = client.saveImagesCmd().withImage(repository, null).exec();
                 TarArchiveInputStream archive = new TarArchiveInputStream(response)) {
                TarArchiveEntry entry;
                while ((entry = archive.getNextEntry()) != null) {
                    if ("manifest.json".equals(entry.getName())) {
                        Set<String> tags = new HashSet<>();
                        for (JsonNode image : JSONTestHelper.getMapper().readTree(archive)) {
                            for (JsonNode tag : image.path("RepoTags")) {
                                tags.add(tag.asText());
                            }
                        }
                        assertThat(tags, containsInAnyOrder(repository + ":first", repository + ":second"));
                        return;
                    }
                }
                fail("Image archive did not include manifest.json");
            } finally {
                client.removeImageCmd(repository + ":second").exec();
            }
        } finally {
            client.removeImageCmd(repository + ":first").exec();
        }
    }

    @Test
    public void saveMultipleImages() throws Exception {
        try (
            InputStream inputStream = dockerRule.getClient().saveImagesCmd()
                // Not a real life use-case but "busybox" is the only one I dare to assume is really there.
                .withImage("busybox", "latest")
                .withImage("busybox", "latest")
                .exec();
            InputStream image = IOUtils.toBufferedInputStream(inputStream)
        ) {
            assertThat(image.read(), not(-1));
        }
    }

}
