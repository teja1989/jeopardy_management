package com.jeopardy.processor.ops;

import com.jeopardy.processor.ProcessorRuntime;
import com.jeopardy.processor.archive.RawArchiveWriter;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** {@code /actuator/lanes}: lanes on this instance, the active bundle and the archive path (FR-031). Authenticated. */
@Component
@Endpoint(id = "lanes")
public class LanesEndpoint {

    private final ProcessorRuntime runtime;

    public LanesEndpoint(ProcessorRuntime runtime) {
        this.runtime = runtime;
    }

    @ReadOperation
    public Map<String, Object> lanes() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bundleVersion", runtime.bundles().current().version());
        out.put("lanes", runtime.lanes().statuses());
        RawArchiveWriter w = runtime.archiveWriter();
        if (w != null) {
            Map<String, Object> archive = new LinkedHashMap<>();
            archive.put("queuedBatches", w.queued());
            archive.put("coolingDown", w.coolingDown());
            archive.put("lastError", w.lastError());
            out.put("archive", archive);
        }
        return out;
    }
}
