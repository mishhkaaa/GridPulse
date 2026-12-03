"""Where do the stack's containers live? Test tools reach PostgreSQL and Kafka by executing a command inside the component.

    GRIDPULSE_RUNTIME=compose (default)  ->  docker exec <GRIDPULSE_PROJECT>-<component>-1 ...
    GRIDPULSE_RUNTIME=k8s                ->  kubectl exec -n <GRIDPULSE_K8S_NAMESPACE|gridpulse> deploy/<component> -- ...

`exec_prefix("postgres")` returns the argv prefix; callers append the command. Nothing else about the tools changes.
"""
from __future__ import annotations

import os
import shutil

RUNTIME = os.environ.get("GRIDPULSE_RUNTIME", "compose").lower()
NAMESPACE = os.environ.get("GRIDPULSE_K8S_NAMESPACE", "gridpulse")


def exec_prefix(component: str) -> list[str]:
    if RUNTIME == "k8s":
        return [shutil.which("kubectl") or "kubectl", "exec", "-n", NAMESPACE, f"deploy/{component}", "--"]
    docker = shutil.which("docker") or r"C:\Users\mishk\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe"
    return [docker, "exec", os.environ.get("GRIDPULSE_PROJECT", "gridpulse") + f"-{component}-1"]
