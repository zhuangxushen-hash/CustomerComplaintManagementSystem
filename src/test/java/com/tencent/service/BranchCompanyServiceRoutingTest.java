package com.tencent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tencent.db.LocalDbService;
import com.tencent.entity.BranchCompany;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BranchCompanyServiceRoutingTest {

    @TempDir
    Path tempDir;

    private BranchCompanyService service;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        service = new BranchCompanyService(new LocalDbService(mapper), tempDir.resolve("branches.json").toString());
        service.init();
    }

    @Test
    void resolveForHttpRouting_invalidBranchIdReturnsNull() {
        assertNull(service.resolveForHttpRouting("invalid-id", "tenant-a"));
    }

    @Test
    void resolveForHttpRouting_disabledBranchReturnsNull() {
        BranchCompany branch = service.addBranch(newBranch("disabled-branch", "proxy.test", 443));
        service.updateBranch(branch.getId(), disabledPatch());
        assertNull(service.resolveForHttpRouting(branch.getId(), "tenant-b"));
    }

    @Test
    void isBranchSchedulable_rejectsInvalidAndDisabled() {
        assertFalse(service.isBranchSchedulable("missing", "tenant-c"));
        BranchCompany branch = service.addBranch(newBranch("sched-disabled", "proxy2.test", 443));
        service.updateBranch(branch.getId(), disabledPatch());
        assertFalse(service.isBranchSchedulable(branch.getId(), "tenant-d"));
    }

    @Test
    void addBranch_normalizesDomainOnSave() {
        BranchCompany saved = service.addBranch(newBranch("hn", "https://hn.example.com/", 443));
        BranchCompany loaded = service.getById(saved.getId());
        assertNotNull(loaded);
        assertEquals("hn.example.com", loaded.getDomain());
    }

    private static BranchCompany newBranch(String name, String domain, int port) {
        BranchCompany b = new BranchCompany();
        b.setName(name);
        b.setDomain(domain);
        b.setPort(port);
        b.setEnabled(true);
        return b;
    }

    private static BranchCompany disabledPatch() {
        BranchCompany patch = new BranchCompany();
        patch.setEnabled(false);
        return patch;
    }
}
