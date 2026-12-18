package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/** The per-attempt key lives in private runner storage. Archives and database reports never contain it. */
final class CheckpointSecrets {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<PosixFilePermission> OWNER_RW = PosixFilePermissions.fromString("rw-------");
    private final byte[] key;
    private final String scope;
    private CheckpointSecrets(byte[] key,String scope) { this.key=key; this.scope=scope; }

    static CheckpointSecrets open(Path directory, JobManifest job, boolean create) {
        Path file=directory.resolve("checkpoint.key");
        try {
            var account = ProcessHandle.current().info().user().orElseThrow();
            var worker = directory.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
            boolean posix = Files.getFileStore(directory).supportsFileAttributeView(PosixFileAttributeView.class);
            if (create) {
                var permissions = posix ? PosixFilePermissions.asFileAttribute(OWNER_RW) : privateAcl(worker);
                try (var channel=Files.newByteChannel(file,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE),permissions)) {
                    // An elevated Windows process may initially assign its Administrators group as owner.
                    if (!posix && !Files.getOwner(file,LinkOption.NOFOLLOW_LINKS).equals(worker)) Files.setOwner(file,worker);
                    requirePrivate(file,worker,posix);
                    var buffer=ByteBuffer.allocate(32);
                    RANDOM.nextBytes(buffer.array());
                    try { while(buffer.hasRemaining()) channel.write(buffer); }
                    finally { Arrays.fill(buffer.array(), (byte)0); }
                }
            }
            file=RunnerFiles.regular(directory,file.getFileName().toString());
            requirePrivate(file,worker,posix);
            byte[] bytes;
            try (var stream=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) { bytes=stream.readNBytes(33); }
            if(bytes.length!=32) throw unknown();
            return new CheckpointSecrets(bytes,job.taskId()+"/"+job.attemptId()+"/"+job.snapshotSha256());
        } catch(Exception e) { throw unknown(); }
    }
    private static FileAttribute<List<AclEntry>> privateAcl(UserPrincipal worker) {
        var entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(worker)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        return new FileAttribute<>() {
            public String name() { return "acl:acl"; }
            public List<AclEntry> value() { return List.of(entry); }
        };
    }
    private static void requirePrivate(Path file, UserPrincipal worker, boolean posix) throws Exception {
        if (!Files.getOwner(file,LinkOption.NOFOLLOW_LINKS).equals(worker)) throw unknown();
        if (posix) {
            if (!Files.getPosixFilePermissions(file,LinkOption.NOFOLLOW_LINKS).equals(OWNER_RW)) throw unknown();
        } else {
            var acl=Files.getFileAttributeView(file,AclFileAttributeView.class,LinkOption.NOFOLLOW_LINKS).getAcl();
            if (acl.isEmpty() || acl.stream().anyMatch(e -> !e.principal().equals(worker) || e.type()!=AclEntryType.ALLOW))
                throw unknown();
        }
    }
    String digest(String request) {
        try {
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(request.getBytes(StandardCharsets.UTF_8)));
        } catch(Exception e) { throw unknown(); }
    }
    String seal(String field,Object value) {
        try {
            byte[] iv=new byte[12]; RANDOM.nextBytes(iv);
            byte[] data=cipher(Cipher.ENCRYPT_MODE,iv,field).doFinal(JsonSupport.canonical(JsonSupport.tree(value)).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length+data.length).put(iv).put(data).array());
        } catch(Exception e) { throw unknown(); }
    }
    JsonNode read(String field,String encoded) {
        try {
            byte[] all=Base64.getDecoder().decode(encoded);
            byte[] plain=cipher(Cipher.DECRYPT_MODE,Arrays.copyOf(all,12),field).doFinal(all,12,all.length-12);
            return JsonSupport.tree(new String(plain,StandardCharsets.UTF_8));
        } catch(Exception e) { throw unknown(); }
    }
    private Cipher cipher(int mode,byte[] iv,String field) throws Exception {
        var cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
        cipher.updateAAD((scope+"/"+field).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
    static ApiException unknown() { return new ApiException(409,"CHECKPOINT_UNKNOWN","Checkpoint requires verification"); }
}
