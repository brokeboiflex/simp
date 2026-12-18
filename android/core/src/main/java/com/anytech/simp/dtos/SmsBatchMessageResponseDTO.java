package com.anytech.simp.dtos;

public class SmsBatchMessageResponseDTO {

    private String message;
    private String recipientPreview;
    private String status;

    public SmsBatchMessageResponseDTO() {
    }

    public String getMessage() {
        return message;
    }

    public String getRecipientPreview() {
        return recipientPreview;
    }

    public String getStatus() {
        return status;
    }
}
