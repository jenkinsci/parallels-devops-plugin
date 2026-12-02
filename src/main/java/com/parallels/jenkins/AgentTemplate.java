package com.parallels.jenkins;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.model.Label;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

import java.io.Serializable;

/**
 * Per-VM-type configuration. One {@code AgentTemplate} maps to one VM type in
 * Parallels DevOps Service. The available provisioning strategies are rendered via
 * {@code <f:dropdownDescriptorSelector>}.
 */
public class AgentTemplate extends AbstractDescribableImpl<AgentTemplate> implements Serializable {

    private static final String DEFAULT_AGENT_WORKSPACE_DIR = "/tmp/jenkins-agent";
    private static final String DEFAULT_VM_USER = "";
    private static final int ONE_SHOT_EXECUTORS = 1;

    /**
     * Prefix used for generated VM names when {@link #vmNamePrefix} is left blank.
     * Preserves the plugin's historical {@code jenkins-<label>-<timestamp>} naming.
     */
    private static final String DEFAULT_VM_NAME_PREFIX = "jenkins";

    private static final long serialVersionUID = 1L;

    private final String templateLabel;
    /** OS user account used to run commands on the VM via the execute API. */
    private String vmUser = DEFAULT_VM_USER;
    /**
     * Prefix for names of VMs generated from this template. When blank, the
     * historical {@code jenkins} prefix is used. Lets VMs from different Jenkins
     * controllers that share one Parallels DevOps host be told apart by name.
     */
    private String vmNamePrefix = "";
    /** Path to Java on the agent VM (default: {@code java}). */
    private String javaPath = "java";
    /** Extra JVM flags passed to the inbound agent remoting process. */
    private String jvmOptions = "";
    /** Connection timeout for inbound agent to connect to Jenkins controller (seconds). */
    private int agentConnectionTimeoutSec = 300;
    /**
     * Filesystem path used as the Jenkins agent workspace on the provisioned VM.
     * Defaults to {@code /tmp/jenkins-agent} for compatibility with existing test images.
     * Override with a path that suits your VM image.
     */
    private String agentWorkspaceDir = DEFAULT_AGENT_WORKSPACE_DIR;
    private int numExecutors = ONE_SHOT_EXECUTORS;
    private int vmReadyTimeoutSeconds = 600;  // 10 min — covers VM boot + agent readiness after creation
    private int vmReadyPollIntervalSeconds = 10;

    /**
     * Legacy field kept solely for XStream migration of configs saved before the
     * {@link ProvisioningConfig} refactor. XStream deserializes it from old XML;
     * {@link #readResolve()} promotes it into a {@link CloneProvisioningConfig}.
     */
    @Deprecated
    private String baseVmName;

    /**
     * Encapsulates all provisioning-strategy-specific fields (e.g. base VM name
     * for clone mode, catalog ID/URL for catalog mode).
     */
    private ProvisioningConfig provisioningConfig;

    @DataBoundConstructor
    public AgentTemplate(String templateLabel) {
        this.templateLabel = templateLabel;
    }

    public String getTemplateLabel() { return templateLabel; }
    public String getVmUser() { return vmUser; }
    public String getVmNamePrefix() { return vmNamePrefix; }
    public String getJavaPath() { return javaPath; }
    public String getJvmOptions() { return jvmOptions; }
    public int getAgentConnectionTimeoutSec() { return agentConnectionTimeoutSec; }
    public String getAgentWorkspaceDir() { return agentWorkspaceDir; }
    public int getNumExecutors() { return ONE_SHOT_EXECUTORS; }
    public int getVmReadyTimeoutSeconds() { return vmReadyTimeoutSeconds; }
    public int getVmReadyPollIntervalSeconds() { return vmReadyPollIntervalSeconds; }
    public ProvisioningConfig getProvisioningConfig() { return provisioningConfig; }

    public boolean canProvision() {
        return provisioningConfig != null && provisioningConfig.canProvision();
    }

    public PrlDevopsPlannedNode provision(String cloudName,
                                          Label label,
                                          com.parallels.jenkins.api.PrlDevopsApiClient apiClient,
                                          java.time.Duration timeout,
                                          java.time.Duration pollInterval,
                                          java.util.concurrent.ExecutorService executor)
            throws com.parallels.jenkins.api.exception.PrlApiException {
        if (provisioningConfig == null) {
            throw new com.parallels.jenkins.api.exception.PrlApiException(
                    "No provisioning mode is configured for template '" + templateLabel + "'.");
        }
        return provisioningConfig.provision(cloudName, this, label, apiClient, timeout, pollInterval, executor);
    }

    /**
     * Builds a unique name for a VM provisioned from this template.
     *
     * <p>The name is {@code <prefix>-<label>-<timestamp>}, where {@code prefix}
     * is {@link #vmNamePrefix} when set and {@value #DEFAULT_VM_NAME_PREFIX}
     * otherwise. The {@code System.currentTimeMillis()} suffix keeps the name
     * unique, which the Parallels DevOps Service requires. Leaving the prefix
     * unset reproduces the plugin's historical {@code jenkins-<label>-<timestamp>}
     * naming exactly, so existing configurations are unaffected.
     *
     * @param label the Jenkins label this VM is being provisioned for.
     * @return a unique generated VM name.
     */
    public String generateVmName(Label label) {
        String prefix = (vmNamePrefix != null && !vmNamePrefix.isBlank())
                ? vmNamePrefix.trim() : DEFAULT_VM_NAME_PREFIX;
        return prefix + "-" + label + "-" + System.currentTimeMillis();
    }

    /**
     * XStream deserialization hook. Migrates old configs that stored
     * {@code baseVmName} directly on this class (before the
     * {@link ProvisioningConfig} refactor) into a {@link CloneProvisioningConfig}.
     * Also guards against {@code null} for configs that predate both fields.
     */
    protected Object readResolve() {
        if (provisioningConfig == null) {
            //noinspection deprecation
            provisioningConfig = new CloneProvisioningConfig(baseVmName != null ? baseVmName : "");
        }
        if (agentWorkspaceDir == null || agentWorkspaceDir.isBlank()) {
            agentWorkspaceDir = DEFAULT_AGENT_WORKSPACE_DIR;
        }
        if (vmUser == null) {
            vmUser = DEFAULT_VM_USER;
        }
        if (vmNamePrefix == null) {
            vmNamePrefix = "";
        }
        if (javaPath == null || javaPath.isBlank()) {
            javaPath = "java";
        }
        if (jvmOptions == null) {
            jvmOptions = "";
        }
        if (agentConnectionTimeoutSec <= 0) {
            agentConnectionTimeoutSec = 300;
        }
        numExecutors = ONE_SHOT_EXECUTORS;
        return this;
    }

    public String getBaseVmName() {
        return provisioningConfig instanceof CloneProvisioningConfig c ? c.getBaseVmName() : null;
    }

    public String getArchitecture() {
        return provisioningConfig instanceof CatalogProvisioningConfig c ? c.getArchitecture() : "arm64";
    }

    public String getCatalogId() {
        return provisioningConfig instanceof CatalogProvisioningConfig c ? c.getCatalogId() : null;
    }

    public String getCatalogVersion() {
        return provisioningConfig instanceof CatalogProvisioningConfig c ? c.getCatalogVersion() : "latest";
    }

    public String getCatalogUrl() {
        return provisioningConfig instanceof CatalogProvisioningConfig c ? c.getCatalogUrl() : null;
    }

    public String getCatalogCredentialsId() {
        return provisioningConfig instanceof CatalogProvisioningConfig c ? c.getCatalogCredentialsId() : null;
    }

    @DataBoundSetter
    public void setVmUser(String vmUser) {
        this.vmUser = vmUser != null ? vmUser.trim() : DEFAULT_VM_USER;
    }

    @DataBoundSetter
    public void setVmNamePrefix(String vmNamePrefix) {
        this.vmNamePrefix = vmNamePrefix != null ? vmNamePrefix.trim() : "";
    }

    @DataBoundSetter
    public void setAgentConnectionTimeoutSec(int agentConnectionTimeoutSec) {
        this.agentConnectionTimeoutSec = agentConnectionTimeoutSec > 0 ? agentConnectionTimeoutSec : 300;
    }

    @DataBoundSetter
    public void setJavaPath(String javaPath) {
        this.javaPath = (javaPath != null && !javaPath.isBlank()) ? javaPath : "java";
    }

    @DataBoundSetter
    public void setJvmOptions(String jvmOptions) {
        this.jvmOptions = jvmOptions != null ? jvmOptions : "";
    }



    @DataBoundSetter
    public void setAgentWorkspaceDir(String agentWorkspaceDir) {
        this.agentWorkspaceDir = (agentWorkspaceDir != null && !agentWorkspaceDir.isBlank())
                ? agentWorkspaceDir : DEFAULT_AGENT_WORKSPACE_DIR;
    }

    @DataBoundSetter
    public void setNumExecutors(int numExecutors) {
        this.numExecutors = ONE_SHOT_EXECUTORS;
    }

    @DataBoundSetter
    public void setVmReadyTimeoutSeconds(int vmReadyTimeoutSeconds) {
        this.vmReadyTimeoutSeconds = vmReadyTimeoutSeconds;
    }

    @DataBoundSetter
    public void setVmReadyPollIntervalSeconds(int vmReadyPollIntervalSeconds) {
        this.vmReadyPollIntervalSeconds = vmReadyPollIntervalSeconds;
    }

    @DataBoundSetter
    public void setProvisioningConfig(ProvisioningConfig provisioningConfig) {
        this.provisioningConfig = provisioningConfig != null
                ? provisioningConfig : new CatalogProvisioningConfig("");
    }

    /**
     * Returns {@code true} when this template's label set satisfies the given
     * Jenkins {@link Label} expression.
     */
    public boolean matches(Label label) {
        if (label == null) {
            return true;
        }
        return label.matches(Label.parse(templateLabel));
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<AgentTemplate> {

        @Override
        public String getDisplayName() {
            return "VM Template";
        }

        @Override
        public AgentTemplate newInstance(StaplerRequest2 req, JSONObject formData) throws FormException {
            return (AgentTemplate) super.newInstance(req, formData);
        }

        public Descriptor<ProvisioningConfig> getCatalogProvisioningConfigDescriptor() {
            return Jenkins.get().getDescriptor(CatalogProvisioningConfig.class);
        }

        public java.util.List<Descriptor<ProvisioningConfig>> getApplicableProvisioningConfigs() {
            java.util.List<Descriptor<ProvisioningConfig>> result = new java.util.ArrayList<>();
            Descriptor<ProvisioningConfig> catalogDesc = Jenkins.get().getDescriptor(CatalogProvisioningConfig.class);
            if (catalogDesc != null) {
                result.add(catalogDesc);
            }
            Descriptor<ProvisioningConfig> cloneDesc = Jenkins.get().getDescriptor(CloneProvisioningConfig.class);
            if (cloneDesc != null) {
                result.add(cloneDesc);
            }
            return result;
        }
    }
}
