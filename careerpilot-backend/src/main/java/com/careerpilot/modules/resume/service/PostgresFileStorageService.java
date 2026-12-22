package com.careerpilot.modules.resume.service;

import com.careerpilot.common.exception.BadRequestException;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

@Service
@Profile("prod")
@Transactional(propagation = Propagation.MANDATORY)
public class PostgresFileStorageService implements FileStorageService {
    private static final String PREFIX = "postgres:";
    private final JdbcTemplate jdbc;

    public PostgresFileStorageService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String storeFile(MultipartFile file, UUID resumeId) {
        try {
            jdbc.update("INSERT INTO resume_files (file_id, pdf) VALUES (?, ?)",
                    resumeId, file.getBytes());
            return PREFIX + resumeId;
        } catch (IOException e) {
            throw new BadRequestException("Could not read uploaded PDF");
        }
    }

    @Override
    public void deleteFile(String filePath) {
        if (filePath != null && filePath.startsWith(PREFIX)) {
            jdbc.update("DELETE FROM resume_files WHERE file_id = ?",
                    UUID.fromString(filePath.substring(PREFIX.length())));
        }
    }
}
