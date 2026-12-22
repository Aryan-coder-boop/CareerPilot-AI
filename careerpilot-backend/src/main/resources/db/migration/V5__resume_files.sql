CREATE TABLE resume_files (
    file_id UUID PRIMARY KEY,
    pdf BYTEA NOT NULL CHECK (octet_length(pdf) BETWEEN 1 AND 5242880)
);
REVOKE ALL ON resume_files FROM PUBLIC;
