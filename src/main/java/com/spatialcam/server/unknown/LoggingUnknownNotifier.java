package com.spatialcam.server.unknown;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class LoggingUnknownNotifier implements UnknownNotifier{
    @Override
    public void newUnknown(UnknownDetection d) {
        log.info("NEW UNKNOWN PERSON camera={} local_id={} event_id={} at {} (closest={} {})",
                d.cameraId(), d.localId(), d.eventId(), d.detectedAt(),
                d.bestProfileId() == null ? "-" : d.bestProfileId(), d.bestScore());
    }
}
