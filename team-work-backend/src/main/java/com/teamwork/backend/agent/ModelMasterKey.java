package com.teamwork.backend.agent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

@Component
final class ModelMasterKey {
    private final String key;

    ModelMasterKey(@Value("${TEAM_WORK_MODEL_MASTER_KEY:}") String configured,
                   @Value("${team-work.model.key-directory:${user.home}/.team-work}") String directory) {
        key = configured.isBlank() ? local(Path.of(directory)) : configured.strip();
    }

    String value() { return key; }

    // Never replace an unreadable or damaged key. A deployment may still use keyless providers.
    private static synchronized String local(Path directory) {
        try {
            Files.createDirectories(directory);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return "";
            Path file = directory.resolve("model-master.key");
            boolean posix = Files.getFileStore(directory).supportsFileAttributeView("posix");
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                if (posix) {
                    Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                } else {
                    Files.createFile(file);
                    // Set the ACL while the new file is empty. Never change permissions on an existing key.
                    String user = System.getProperty("user.name");
                    var process = new ProcessBuilder(Path.of(System.getenv("SystemRoot"),"System32","icacls.exe").toString(),
                            file.toString(), "/inheritance:r", "/grant:r", user + ":F")
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    if (process.waitFor()!=0) return "";
                }
                if (!privateFile(file,posix)) return "";
                byte[] bytes = new byte[32];
                new SecureRandom().nextBytes(bytes);
                Files.writeString(file, Base64.getEncoder().encodeToString(bytes), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            }
            if (!privateFile(file,posix) || Files.size(file)>128) return "";
            return Files.readString(file).strip();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (IOException | RuntimeException unavailable) {
            return "";
        }
    }

    private static boolean privateFile(Path file,boolean posix) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        var user = file.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (posix) return Files.getOwner(file).equals(user) && Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE).containsAll(Files.getPosixFilePermissions(file));
        var acl = Files.getFileAttributeView(file,AclFileAttributeView.class).getAcl();
        return !acl.isEmpty() && acl.stream().noneMatch(entry ->
                entry.type()==AclEntryType.ALLOW && !entry.principal().equals(user));
    }
}
