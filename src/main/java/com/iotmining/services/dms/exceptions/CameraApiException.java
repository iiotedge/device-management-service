package com.iotmining.services.dms.exceptions;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Names the problem and the fields concerned, never a submitted value. */
public class CameraApiException extends RuntimeException {

    /** @param pointer JSON pointer into the request body, for example {@code /lanWhep/port} */
    public record InvalidField(String pointer, String detail) {
    }

    private final CameraProblem problem;
    private final transient List<InvalidField> invalidFields;
    private final UUID heldBy;

    public CameraApiException(CameraProblem problem) {
        this(problem, List.of());
    }

    public CameraApiException(CameraProblem problem, List<InvalidField> invalidFields) {
        this(problem, invalidFields, null);
    }

    private CameraApiException(CameraProblem problem, List<InvalidField> invalidFields, UUID heldBy) {
        super(problem.name() + (invalidFields.isEmpty() ? "" : " " + invalidFields));
        this.problem = problem;
        this.invalidFields = List.copyOf(invalidFields);
        this.heldBy = heldBy;
    }

    /** @param heldBy the device that has the id; for the log only, never part of the answer */
    public static CameraApiException alreadyClaimed(UUID heldBy) {
        return new CameraApiException(CameraProblem.ALREADY_CLAIMED, List.of(), heldBy);
    }

    public Optional<UUID> heldBy() {
        return Optional.ofNullable(heldBy);
    }

    public CameraProblem problem() {
        return problem;
    }

    public List<InvalidField> invalidFields() {
        return invalidFields;
    }
}
