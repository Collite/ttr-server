# tatrman-service

The Helm library chart every per-service chart under `<component>/k8s` depends on. It renders the Deployment and Service, labels, image tag, probes and the shared volume mounts; each chart supplies only its values and its `<chart>.env` template.

Documentation: [tatrman-service library chart](../../../docs/reference/library-chart.md)
