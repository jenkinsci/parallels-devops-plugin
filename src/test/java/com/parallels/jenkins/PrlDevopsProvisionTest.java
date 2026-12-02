package com.parallels.jenkins;

import com.parallels.jenkins.api.PrlDevopsApiClient;
import com.parallels.jenkins.api.dto.CloneRequest;
import com.parallels.jenkins.api.dto.CloneResponse;
import com.parallels.jenkins.api.dto.CreateVmRequest;
import com.parallels.jenkins.api.dto.CreateVmResponse;
import com.parallels.jenkins.api.dto.VmStatusResponse;
import com.parallels.jenkins.api.exception.PrlApiException;
import com.parallels.jenkins.api.exception.PrlApiTimeoutException;
import hudson.model.Label;
import hudson.model.Node;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JenkinsRule-based tests for {@link PrlDevopsCloud#provision} and
 * {@link PrlDevopsPlannedNode}.
 *
 * <p>A hand-rolled stub of {@link PrlDevopsApiClient} is injected via a
 * {@link TestableCloud} subclass that overrides {@link PrlDevopsCloud#buildApiClient()},
 * so no live Parallels DevOps server is required.
 */
@WithJenkins
class PrlDevopsProvisionTest {

    // -------------------------------------------------------------------------
    // Stub API client
    // -------------------------------------------------------------------------

    private static class StubApiClient implements PrlDevopsApiClient {

        final String vmId;
        final String ip;
        volatile boolean deleteVmCalled = false;
        /** Name of the last VM the stub was asked to create (clone or catalog). */
        volatile String lastCreatedVmName;

        StubApiClient(String vmId, String ip) {
            this.vmId = vmId;
            this.ip = ip;
        }

        @Override
        public com.parallels.jenkins.api.ConnectionMode getConnectionMode() {
            return com.parallels.jenkins.api.ConnectionMode.HOST;
        }

        @Override
        public CloneResponse cloneVm(String sourceVmId, CloneRequest request) throws PrlApiException {
            this.lastCreatedVmName = request.getCloneName();
            CloneResponse resp = new CloneResponse();
            resp.setId(vmId);
            resp.setStatus("created");
            return resp;
        }

        @Override
        public void startVm(String id) {
            // no-op stub — VM is already in a startable state in tests
        }

        @Override
        public CreateVmResponse createVmFromCatalog(CreateVmRequest request) {
            this.lastCreatedVmName = request.getName();
            CreateVmResponse resp = new CreateVmResponse();
            resp.setId(vmId);
            resp.setName(request.getName());
            resp.setCurrentState("stopped");
            return resp;
        }

        @Override
        public VmStatusResponse getVmStatus(String id) throws PrlApiException {
            VmStatusResponse resp = new VmStatusResponse();
            resp.setId(id);
            resp.setStatus("running");
            resp.setIpConfigured(ip);
            return resp;
        }

        @Override
        public void deleteVm(String id) {
            deleteVmCalled = true;
        }

        @Override
        public VmStatusResponse waitForVmReady(String id, String vmUser, Duration timeout, Duration interval)
                throws PrlApiException {
            return getVmStatus(id);
        }

        @Override
        public com.parallels.jenkins.api.dto.ExecuteResponse executeCommand(
                String id, com.parallels.jenkins.api.dto.ExecuteRequest request) {
            com.parallels.jenkins.api.dto.ExecuteResponse resp =
                    new com.parallels.jenkins.api.dto.ExecuteResponse();
            resp.setStdout("prl-ready");
            resp.setExitCode(0);
            return resp;
        }
    }

    // -------------------------------------------------------------------------
    // PrlDevopsCloud subclass with injectable API client
    // -------------------------------------------------------------------------

    private static class TestableCloud extends PrlDevopsCloud {

        private final PrlDevopsApiClient injectedClient;

        TestableCloud(String name, PrlDevopsApiClient client) {
            super(name);
            this.injectedClient = client;
        }

        @Override
        protected PrlDevopsApiClient buildApiClient() {
            return injectedClient;
        }
    }

    // -------------------------------------------------------------------------
    // Helper
    // -------------------------------------------------------------------------

    private TestableCloud buildCloud(String cloudName, PrlDevopsApiClient client, int maxAgents) {
        AgentTemplate template = new AgentTemplate("macos-sonoma");
        template.setProvisioningConfig(new CloneProvisioningConfig("macOS-Sonoma-base"));
        template.setNumExecutors(1);
        template.setVmReadyTimeoutSeconds(10);
        template.setVmReadyPollIntervalSeconds(1);

        TestableCloud cloud = new TestableCloud(cloudName, client);
        cloud.setServiceUrl("http://localhost:9999");
        cloud.setCredentialsId("dummy-cred");
        cloud.setMaxAgents(maxAgents);

        List<AgentTemplate> templates = new ArrayList<>();
        templates.add(template);
        cloud.setTemplates(templates);
        return cloud;
    }

    // -------------------------------------------------------------------------
    // Tests — happy path
    // -------------------------------------------------------------------------

    @Test
    void provision_returnsOneNode_forMatchingLabelAndExcessWorkloadOne(JenkinsRule r) throws Exception {
        StubApiClient stub = new StubApiClient("vm-abc-123", "192.168.1.42");
        TestableCloud cloud = buildCloud("PrlCloud", stub, 5);

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);

        assertEquals(1, nodes.size());
        NodeProvisioner.PlannedNode planned = nodes.iterator().next();
        assertEquals("prl-vm-abc-123", planned.displayName);
        assertEquals(1, planned.numExecutors);
    }

    @Test
    void plannedNode_future_resolvesToPrlDevopsAgent(JenkinsRule r) throws Exception {
        StubApiClient stub = new StubApiClient("vm-def-456", "10.0.0.55");
        TestableCloud cloud = buildCloud("PrlCloud2", stub, 5);

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);

        NodeProvisioner.PlannedNode planned = nodes.iterator().next();
        Node node = planned.future.get(); // blocks until async future completes

        assertNotNull(node);
        assertInstanceOf(PrlDevopsAgent.class, node,
                "Expected PrlDevopsAgent, got: " + node.getClass());

        PrlDevopsAgent agent = (PrlDevopsAgent) node;
        assertEquals("prl-vm-def-456", agent.getNodeName());
        assertEquals("vm-def-456", agent.getVmId());
        assertEquals("PrlCloud2", agent.getCloudName());
        assertInstanceOf(PrlDevopsRetentionStrategy.class, agent.getRetentionStrategy());
    }

    @Test
    void provision_returnsMultipleNodes_whenExcessWorkloadIsGreaterThanOne(JenkinsRule r) throws Exception {
        // Each cloneVm call must return a unique VM ID; our stub always returns the same ID.
        // Override cloneVm to generate distinct IDs per call.
        StubApiClient stub = new StubApiClient("vm-multi", "10.1.2.3") {
            private int counter = 0;

            @Override
            public CloneResponse cloneVm(String sourceVmId, CloneRequest request) throws PrlApiException {
                CloneResponse r = new CloneResponse();
                r.setId("vm-multi-" + (++counter));
                r.setStatus("created");
                return r;
            }

            @Override
            public VmStatusResponse getVmStatus(String id) throws PrlApiException {
                VmStatusResponse r = new VmStatusResponse();
                r.setId(id);
                r.setStatus("running");
                r.setIpConfigured("10.1.2.3");
                return r;
            }
        };

        TestableCloud cloud = buildCloud("PrlCloud3", stub, 5);

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 3);

        assertEquals(3, nodes.size());
    }

    // -------------------------------------------------------------------------
    // Tests — generated VM name / vmNamePrefix
    // -------------------------------------------------------------------------

    @Test
    void provision_usesDefaultJenkinsPrefix_whenVmNamePrefixUnset(JenkinsRule r) {
        StubApiClient stub = new StubApiClient("vm-name-default", "10.0.0.2");
        TestableCloud cloud = buildCloud("PrlNameDefault", stub, 5);

        cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);

        assertNotNull(stub.lastCreatedVmName, "A clone request should have been issued");
        assertTrue(stub.lastCreatedVmName.matches("jenkins-macos-sonoma-\\d+"),
                "Unset prefix must keep the historical jenkins-<label>-<timestamp> name, got: "
                        + stub.lastCreatedVmName);
    }

    @Test
    void provision_appliesVmNamePrefix_toClonedVmName(JenkinsRule r) {
        StubApiClient stub = new StubApiClient("vm-name-prefixed", "10.0.0.3");
        TestableCloud cloud = buildCloud("PrlNamePrefixed", stub, 5);
        cloud.getTemplates().get(0).setVmNamePrefix("ci-prod");

        cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);

        assertNotNull(stub.lastCreatedVmName);
        assertTrue(stub.lastCreatedVmName.matches("ci-prod-macos-sonoma-\\d+"),
                "Prefix must replace the 'jenkins' stem in clone mode, got: " + stub.lastCreatedVmName);
    }

    @Test
    void provision_appliesVmNamePrefix_toCatalogVmName(JenkinsRule r) {
        StubApiClient stub = new StubApiClient("vm-cat-prefixed", "10.0.0.4");

        AgentTemplate template = new AgentTemplate("ubuntu-catalog");
        template.setProvisioningConfig(new CatalogProvisioningConfig("my-catalog"));
        template.setVmNamePrefix("team-a");
        template.setVmReadyTimeoutSeconds(10);
        template.setVmReadyPollIntervalSeconds(1);

        TestableCloud cloud = new TestableCloud("PrlCatalogPrefix", stub);
        cloud.setServiceUrl("http://localhost:9999");
        cloud.setCredentialsId("dummy-cred");
        cloud.setMaxAgents(5);
        List<AgentTemplate> templates = new ArrayList<>();
        templates.add(template);
        cloud.setTemplates(templates);

        cloud.provision(new Cloud.CloudState(Label.get("ubuntu-catalog"), 1), 1);

        assertNotNull(stub.lastCreatedVmName, "A catalog create request should have been issued");
        assertTrue(stub.lastCreatedVmName.matches("team-a-ubuntu-catalog-\\d+"),
                "Prefix must replace the 'jenkins' stem in catalog mode, got: " + stub.lastCreatedVmName);
    }

    // -------------------------------------------------------------------------
    // Tests — maxAgents cap
    // -------------------------------------------------------------------------

    /**
     * maxAgents=0 is the default (unset) value and means unlimited provisioning.
     */
    @Test
    void provision_treatsMaxAgentsZeroAsUnlimited(JenkinsRule r) {
        StubApiClient stub = new StubApiClient("vm-unlim", "1.2.3.4") {
            private int counter = 0;

            @Override
            public CloneResponse cloneVm(String sourceVmId, CloneRequest request) {
                CloneResponse resp = new CloneResponse();
                resp.setId("vm-unlim-" + (++counter));
                resp.setStatus("created");
                return resp;
            }
        };
        TestableCloud cloud = buildCloud("PrlUnlimCloud", stub, 0); // 0 → unlimited

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 2);

        // With maxAgents=0 (unlimited) and excessWorkload=2, 2 nodes should be returned.
        assertEquals(2, nodes.size());
    }

    @Test
    void provision_capsToMaxAgents_whenBudgetIsLessThanExcessWorkload(JenkinsRule r) {
        AtomicInteger cloneCallCount = new AtomicInteger(0);
        StubApiClient stub = new StubApiClient("vm-ltd", "1.2.3.5") {
            @Override
            public CloneResponse cloneVm(String sourceVmId, CloneRequest request) throws PrlApiException {
                int n = cloneCallCount.incrementAndGet();
                CloneResponse resp = new CloneResponse();
                resp.setId("vm-ltd-" + n);
                resp.setStatus("created");
                return resp;
            }
        };

        // maxAgents = 3, excessWorkload = 10 → at most 3 clone calls and 3 planned nodes
        TestableCloud cloud = buildCloud("PrlLtdCloud", stub, 3);

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 10);

        assertEquals(3, nodes.size(), "Expected exactly 3 planned nodes (maxAgents cap)");
        assertEquals(3, cloneCallCount.get(), "Expected exactly 3 clone API calls (maxAgents cap)");
    }

    // -------------------------------------------------------------------------
    // Tests — no matching template
    // -------------------------------------------------------------------------

    @Test
    void provision_returnsEmpty_forNonMatchingLabel(JenkinsRule r) {
        StubApiClient stub = new StubApiClient("vm-no", "0.0.0.0");
        TestableCloud cloud = buildCloud("PrlNoMatch", stub, 5);

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("windows-11"), 1), 1);

        assertTrue(nodes.isEmpty());
    }

    // -------------------------------------------------------------------------
    // Tests — failure + cleanup
    // -------------------------------------------------------------------------

    @Test
    void plannedNode_future_throwsAndDeletesVm_whenWaitForReadyTimesOut(JenkinsRule r) throws Exception {
        StubApiClient stub = new StubApiClient("vm-timeout", "0.0.0.0") {
            @Override
            public VmStatusResponse waitForVmReady(String id, String vmUser, Duration timeout, Duration interval)
                    throws PrlApiException {
                throw new PrlApiTimeoutException(id, timeout);
            }
        };

        TestableCloud cloud = buildCloud("PrlTimeoutCloud", stub, 5);

        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);

        assertEquals(1, nodes.size());

        try {
            nodes.iterator().next().future.get();
            fail("Expected ExecutionException to be thrown");
        } catch (ExecutionException e) {
            assertInstanceOf(PrlApiTimeoutException.class, e.getCause(),
                    "Cause should be PrlApiTimeoutException");
        }

        // Give the cleanup task a moment to run inside the future's catch block.
        Thread.sleep(200);
        assertTrue(stub.deleteVmCalled, "deleteVm() should have been called after failure");
    }

    // -------------------------------------------------------------------------
    // Tests — canProvision
    // -------------------------------------------------------------------------

    @Test
    void canProvision_returnsTrueForConfiguredCloudAndMatchingLabel(JenkinsRule r) {
        TestableCloud cloud = buildCloud("PrlCanProv", new StubApiClient("v", "i"), 5);

        assertTrue(cloud.canProvision(new Cloud.CloudState(Label.get("macos-sonoma"), 1)));
    }

    @Test
    void canProvision_returnsFalseForUnknownLabel(JenkinsRule r) {
        TestableCloud cloud = buildCloud("PrlCantProv", new StubApiClient("v", "i"), 5);

        assertFalse(cloud.canProvision(new Cloud.CloudState(Label.get("unknown-os"), 1)));
    }

    // -------------------------------------------------------------------------
    // Tests — clone API failure
    // -------------------------------------------------------------------------

    @Test
    void provision_returnsEmpty_whenCloneApiThrows500(JenkinsRule r) {
        StubApiClient stub = new StubApiClient("vm-err", "0.0.0.0") {
            @Override
            public CloneResponse cloneVm(String sourceVmId, CloneRequest request) throws PrlApiException {
                throw new PrlApiException(500, "Internal Server Error");
            }
        };

        TestableCloud cloud = buildCloud("PrlClone500Cloud", stub, 5);

        // The cloud's provision loop catches PrlApiException and skips the node —
        // the returned collection should be empty; Jenkins will retry on the next cycle.
        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);

        assertTrue(nodes.isEmpty(),
                "Expected empty list when clone API returns 500 so Jenkins can retry next cycle");
    }

    // -------------------------------------------------------------------------
    // Tests — SSH exhaustion triggers retention cleanup
    // -------------------------------------------------------------------------

    @Test
    void check_callsDeleteVmAndRemovesNode_whenSshRetriesExhausted(JenkinsRule r) throws Exception {
        StubApiClient stub = new StubApiClient("vm-ssh-fail", "10.0.0.1");
        TestableCloud cloud = buildCloud("PrlSshFailCloud", stub, 5);
        r.jenkins.clouds.add(cloud);

        // Provision — future resolves to PrlDevopsAgent
        Collection<NodeProvisioner.PlannedNode> nodes =
                cloud.provision(new Cloud.CloudState(Label.get("macos-sonoma"), 1), 1);
        PrlDevopsAgent agent = (PrlDevopsAgent) nodes.iterator().next().future.get();
        r.jenkins.addNode(agent);

        // Simulate agent launch failure
        PrlDevopsComputerLauncher launcher = (PrlDevopsComputerLauncher) agent.getLauncher();
        launcher.markLaunchFailed();

        PrlDevopsComputer computer = agent.createComputer();

        // Invoke the retention check — should call tearDown immediately
        new PrlDevopsRetentionStrategy().check(computer);

        // Allow the async disconnect future a brief moment
        Thread.sleep(300);

        assertTrue(stub.deleteVmCalled, "deleteVm() must be called when agent launch fails");
        assertNull(r.jenkins.getNode(agent.getNodeName()),
                "Node must be removed from Jenkins after launch failure");
    }
}
