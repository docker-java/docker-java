package com.github.dockerjava.guardrails;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.AsyncDockerCmd;
import com.github.dockerjava.api.command.BuildImageCmd;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.CreateConfigCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.DockerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.JoinSwarmCmd;
import com.github.dockerjava.api.command.PushImageCmd;
import com.github.dockerjava.api.command.RenameContainerCmd;
import com.github.dockerjava.api.command.ResizeContainerCmd;
import com.github.dockerjava.api.command.ResizeExecCmd;
import com.github.dockerjava.api.command.SaveImagesCmd;
import com.github.dockerjava.api.command.SyncDockerCmd;
import com.github.dockerjava.api.command.UpdateServiceCmd;
import com.github.dockerjava.api.command.UpdateSwarmCmd;
import com.github.dockerjava.api.command.UpdateSwarmNodeCmd;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Identifier;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import org.apache.commons.io.IOUtils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Every command that {@link DockerClient} offers. New commands are picked up by reflection.
 */
final class Commands {

    static final String API_VERSION = "1.44";
    static final String PASSWORD = "secret-password";

    private static final File BUILD_CONTEXT = createBuildContext();

    /** Another directory with a Dockerfile, for options that want something that exists. */
    private static final File OTHER_DIRECTORY = new File(BUILD_CONTEXT, "other");

    private final Method factory;
    private final Object[] arguments;
    private final String apiVersion;

    private Commands(Method factory, Object[] arguments, String apiVersion) {
        this.factory = factory;
        this.arguments = arguments;
        this.apiVersion = apiVersion;
    }

    /**
     * @return the same command of a client that was not told which API version to use, which is the default
     */
    Commands withoutApiVersion() {
        return new Commands(factory, arguments, null);
    }

    static List<Commands> all() {
        List<Commands> commands = new ArrayList<>();
        Method[] methods = DockerClient.class.getMethods();
        Arrays.sort(methods, Comparator.comparing(Method::toString));
        for (Method method : methods) {
            if (!DockerCmd.class.isAssignableFrom(method.getReturnType())) {
                continue;
            }
            List<Object> firstArguments = method.getParameterCount() == 0
                ? Collections.singletonList(null)
                : argument(method.getParameterTypes()[0]);
            for (Object first : firstArguments) {
                Object[] arguments = new Object[method.getParameterCount()];
                for (int i = 0; i < arguments.length; i++) {
                    arguments[i] = i == 0 ? first : argument(method.getParameterTypes()[i]).get(0);
                }
                commands.add(new Commands(method, arguments, API_VERSION));
            }
        }
        return commands;
    }

    private static List<Object> argument(Class<?> type) {
        if (type == File.class) {
            return Collections.singletonList(BUILD_CONTEXT);
        } else if (type.isEnum()) {
            return Arrays.asList((Object[]) type.getEnumConstants());
        }
        // Not Samples.TEXT, otherwise it would go unnoticed when a "with" method does not replace the initial value.
        if (type == Identifier.class) {
            return Collections.singletonList(Identifier.fromCompoundString("initial-value"));
        }
        return Collections.singletonList(type == String.class ? "initial-value" : Samples.of(type));
    }

    private static File createBuildContext() {
        try {
            File context = Files.createTempDirectory("guardrails").toFile();
            // Deleted in reverse order.
            for (File directory : Arrays.asList(context, new File(context, "other"))) {
                directory.mkdir();
                directory.deleteOnExit();
                File dockerfile = new File(directory, "Dockerfile");
                Files.write(dockerfile.toPath(), "FROM scratch\n".getBytes());
                dockerfile.deleteOnExit();
            }
            return context;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    Class<?> type() {
        return factory.getReturnType();
    }

    /**
     * @return values to try for an option with one parameter
     */
    static List<Object> values(Method option) {
        switch (option.getName()) {
            case "withUntilFilter":
                return Collections.singletonList("10m");
            case "withCpushares":
                return Collections.singletonList("7");
            case "withDockerfile":
                return Collections.singletonList(new File(OTHER_DIRECTORY, "Dockerfile"));
            case "withHostResource":
                return Collections.singletonList(OTHER_DIRECTORY.getPath());
            default:
                return Samples.candidates(option.getGenericParameterTypes()[0]);
        }
    }

    /**
     * @return what the daemon's answer (or every item of a streamed answer) is turned into
     */
    Type responseType() {
        for (Type parent : type().getGenericInterfaces()) {
            if (parent instanceof ParameterizedType) {
                Type raw = ((ParameterizedType) parent).getRawType();
                Type[] arguments = ((ParameterizedType) parent).getActualTypeArguments();
                if (raw == SyncDockerCmd.class) {
                    return arguments[0];
                } else if (raw == AsyncDockerCmd.class) {
                    return arguments[1];
                }
            }
        }
        throw new IllegalStateException("No response type for " + type());
    }

    /**
     * @return a new command with everything set that the command cannot do without
     */
    DockerCmd<?> create(RecordingDockerHttpClient httpClient) {
        return create(httpClient, null);
    }

    /**
     * @param option the option that will be set next, or null
     */
    DockerCmd<?> create(RecordingDockerHttpClient httpClient, Method option) {
        DockerCmd<?> command = createIncomplete(httpClient);
        if (command instanceof CreateContainerCmd) {
            // Addresses and aliases only exist in user-defined networks.
            ((CreateContainerCmd) command).withHostConfig(HostConfig.newHostConfig().withNetworkMode("network"));
        } else if (command instanceof ConnectToNetworkCmd) {
            ((ConnectToNetworkCmd) command).withNetworkId("network").withContainerId("container");
        } else if (command instanceof DisconnectFromNetworkCmd) {
            ((DisconnectFromNetworkCmd) command).withNetworkId("network").withContainerId("container");
        } else if (command instanceof InspectNetworkCmd) {
            ((InspectNetworkCmd) command).withNetworkId("network");
        } else if (command instanceof CreateNetworkCmd) {
            ((CreateNetworkCmd) command).withName("network");
        } else if (command instanceof CopyArchiveToContainerCmd) {
            // There can only be one source.
            if (option == null || !option.getName().equals("withTarInputStream")) {
                ((CopyArchiveToContainerCmd) command).withHostResource(BUILD_CONTEXT.getPath());
            }
        } else if (command instanceof CreateConfigCmd) {
            ((CreateConfigCmd) command).withName("config").withData(new byte[] {1});
        } else if (command instanceof RenameContainerCmd) {
            ((RenameContainerCmd) command).withName("name");
        } else if (command instanceof ResizeContainerCmd) {
            ((ResizeContainerCmd) command).withSize(1, 2);
        } else if (command instanceof ResizeExecCmd) {
            ((ResizeExecCmd) command).withSize(1, 2);
        } else if (command instanceof SaveImagesCmd) {
            ((SaveImagesCmd) command).withImage("image", "tag");
        } else if (command instanceof UpdateSwarmNodeCmd) {
            ((UpdateSwarmNodeCmd) command).withSwarmNodeId("node").withVersion(1L);
        } else if (command instanceof UpdateServiceCmd) {
            ((UpdateServiceCmd) command).withVersion(1L);
        } else if (command instanceof UpdateSwarmCmd) {
            ((UpdateSwarmCmd) command).withVersion(1L);
        } else if (command instanceof JoinSwarmCmd) {
            ((JoinSwarmCmd) command).withListenAddr("0.0.0.0");
        } else if (command instanceof ExecCreateCmd) {
            ((ExecCreateCmd) command).withCmd("true");
        } else if (command instanceof PushImageCmd) {
            ((PushImageCmd) command).withTag("tag");
        }
        return command;
    }

    /**
     * @return a new command, exactly as {@link DockerClient} returns it
     */
    DockerCmd<?> createIncomplete(RecordingDockerHttpClient httpClient) {
        DockerClient client = DockerClientImpl.getInstance(
            DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost("tcp://localhost:2375")
                .withDockerTlsVerify(false)
                .withDockerConfig(BUILD_CONTEXT.getPath())
                .withRegistryUsername("user").withRegistryPassword(PASSWORD)
                .withApiVersion(apiVersion)
                .build(),
            httpClient
        );
        // A stream can only be read once.
        Object[] fresh = Arrays.stream(arguments).map(it -> it instanceof InputStream ? Samples.of(InputStream.class) : it).toArray();
        DockerCmd<?> command = (DockerCmd<?>) invoke(factory, client, fresh);
        if (command instanceof BuildImageCmd) {
            keepInMemory((BuildImageCmd) command);
        }
        return command;
    }

    /**
     * Otherwise the archive stays open whenever a test does not send the command.
     */
    private static void keepInMemory(BuildImageCmd command) {
        if (command.getTarInputStream() == null) {
            return;
        }
        try (InputStream archive = command.getTarInputStream()) {
            command.withTarInputStream(new ByteArrayInputStream(IOUtils.toByteArray(archive)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Sends the command and returns the request that reached the daemon. The answer is ignored.
     */
    static RecordingDockerHttpClient.Recorded send(DockerCmd<?> command, RecordingDockerHttpClient httpClient) {
        try {
            if (command instanceof AsyncDockerCmd) {
                ((AsyncDockerCmd<?, ?>) command).exec(new ResultCallback.Adapter<>());
            } else {
                ((SyncDockerCmd<?>) command).exec();
            }
        } catch (RuntimeException e) {
            if (httpClient.requests.isEmpty()) {
                throw e;
            }
        }
        try {
            return httpClient.take();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static Object invoke(Method method, Object target, Object... arguments) {
        try {
            method.setAccessible(true);
            return method.invoke(target, arguments);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException) {
                throw (RuntimeException) e.getCause();
            }
            throw new IllegalStateException(method + " failed", e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        String suffix = factory.getParameterCount() > 0 && factory.getParameterTypes()[0].isEnum() ? "(" + arguments[0] + ")" : "";
        return type().getSimpleName() + suffix;
    }
}
