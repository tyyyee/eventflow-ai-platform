package com.eventflow.assistant;

import java.time.Instant;
import static com.eventflow.assistant.AssistantData.*;

public interface AssistantModel {
    String mode();
    ModelAnswer next(Checkpoint checkpoint,String request,Instant now,long remainingMillis);
}
