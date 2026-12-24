package com.localskydive.agent.tools;

interface ISkydiveShizukuService {
    String runShell(String command);
    String dumpUiHierarchyJson(int maxNodes);
    void destroy();
}
