package com.careerpilot.modules.resume.service;

import org.springframework.web.multipart.MultipartFile;
import java.util.UUID;

public interface FileStorageService {
    String storeFile(MultipartFile file, UUID resumeId);
    void deleteFile(String filePath);
}
