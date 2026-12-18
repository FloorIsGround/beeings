package dev.beeings.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Tokenization and greedy output must match llama.cpp (golden files generated with llama.cpp b12503). */
@Execution(ExecutionMode.CONCURRENT)
public class BeeEngineParityTest {
    private static final String[] MODELS = {"BeeLLM-2.0-1M-Mood", "BeeLLM-2.0-12M-Mood"};
    private static final Map<String, BeeEngine> ENGINES = new ConcurrentHashMap<>();

    @BeforeAll
    static void preloadModels() throws IOException {
        for (String model : MODELS) {
            engine(model);
        }
    }

    public static BeeEngine engine(String model) throws IOException {
        BeeEngine e = ENGINES.get(model);
        if (e != null) return e;
        synchronized (ENGINES) {
            e = ENGINES.get(model);
            if (e == null) {
                try (InputStream in = BeeEngineParityTest.class.getResourceAsStream("/beeings/models/" + model + ".gguf")) {
                    assertNotNull(in, "model resource missing: " + model);
                    e = BeeEngine.load(in);
                }
                ENGINES.put(model, e);
            }
            return e;
        }
    }

    static Stream<Arguments> cases() throws IOException {
        Stream.Builder<Arguments> b = Stream.builder();
        for (String m : MODELS) {
            try (InputStream in = BeeEngineParityTest.class.getResourceAsStream("/golden/" + m + ".tsv");
                 BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("#") || line.isEmpty()) continue;
                    String[] f = line.split("\t", -1);
                    b.add(Arguments.of(m, f[0], f[1], f[2]));
                }
            }
        }
        return b.build();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    void matchesLlamaCpp(String model, String prompt, String ids, String expectedReply) throws IOException {
        BeeEngine e = engine(model);
        List<Integer> expectedIds = Arrays.stream(ids.split(",")).map(Integer::valueOf).toList();
        assertEquals(expectedIds, e.promptTokens(prompt), "prompt tokens");
        assertEquals(expectedReply, e.reply(prompt, BeeEngine.Sampling.GREEDY, new Random(0)), "greedy reply");
    }
}
