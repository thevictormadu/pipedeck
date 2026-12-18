# Kubernetes capability spike (PD-060)

Date: 2026-12-17. Read-only commands only, against the owner-approved context `sky-cks-cti-dev-eu-west-1-eks` and
namespace `cp-olympus-leasedo-stable-it` (a dev cluster). No write commands, `exec`, `port-forward`, `config use-context`
or `config set-*` were run, and no Secrets or ConfigMaps were read. Raw output was not saved; tests use synthetic data.

## Versions and access
- kubectl client v1.36.1 (`/usr/local/bin/kubectl`); server v1.36.5-eks (EKS).
- Sign-in is a kubeconfig `exec` plugin: `kubelogin` (`/opt/homebrew/bin`). Without that folder on PATH, kubectl fails
  with `getting credentials: exec: executable kubelogin not found`. An IDE started from the Dock may lack the shell's
  PATH, so PipeDeck gives kubectl a PATH of kubectl's folder + the IDE's PATH + common install folders.
- Listing namespaces is **forbidden** (`cannot list resource "namespaces" … at the cluster scope`): the namespace must
  be typed by the user. PipeDeck never lists namespaces.
- Namespaced reads allowed in the approved namespace: Deployments (1), ReplicaSets (11), Pods (3), Events (0),
  HTTPRoutes `httproutes.gateway.networking.k8s.io` (0), Leases `leases.coordination.k8s.io` (0).

## Timing (one `get -o json` each, sequential, includes kubelogin token cache)
| Command | Time |
|---|---|
| `get deployments` | 0.9 s |
| `get replicasets` | 0.9 s |
| `get pods` | 0.8 s |
| `get events` / `httproutes` / `leases` | 0.8–1.0 s |
| Whole access check (version + 6 gets, 3 at a time, real runner) | 3.2 s |

## Data shapes PipeDeck will use (PD-062)
- Deployment: `metadata.generation` vs `status.observedGeneration`, `deployment.kubernetes.io/revision` annotation,
  `spec.replicas`, `status.{readyReplicas,updatedReplicas,availableReplicas,unavailableReplicas}` (absent when 0),
  conditions `Progressing` (`NewReplicaSetAvailable`) and `Available` (`MinimumReplicasAvailable`), `spec.selector.matchLabels`.
- Pods carry `ownerReferences` → ReplicaSet and the `pod-template-hash` label; container statuses report
  `ready`, `restartCount`, `state` (running/waiting/terminated with reason) and `imageID` **with the image digest**,
  which can later give real build-to-runtime evidence (PD-066) instead of name guessing.
- `logs POD -c C --tail=N` works; `--previous` on a container that never restarted fails with
  `previous terminated container "…" in pod "…" not found` (BadRequest) — shown as "no previous log", not an error.

## Error messages (kubectl 1.36)
| Situation | stderr | PipeDeck |
|---|---|---|
| Unknown context | `error: context "x" does not exist` | Context not found; hint `kubectl config get-contexts` |
| Missing object | `Error from server (NotFound): deployments.apps "x" not found` | Not found |
| CRD not installed | `error: the server doesn't have a resource type "foos"` | Not available on this cluster |
| Unreachable | klog lines `E… memcache.go:265] … dial tcp …: connection refused` | Cluster unreachable |
| Sign-in plugin missing | `… getting credentials: exec: executable kubelogin not found` | Not signed in; names the plugin |
| Forbidden | `Error from server (Forbidden): … cannot list resource …` | Not allowed (per resource) |
| No previous container | `Error from server (BadRequest): previous terminated container …` | No previous log |

## Allowlist (enforced in `KubeReadOnly` before any process starts)
- `version --client -o json`; `--context C version -o json`; `config get-contexts -o name` (local).
- `--context C --namespace N --request-timeout=Ns get {deployments|replicasets|pods|events|services|httproutes.gateway.networking.k8s.io|leases.coordination.k8s.io} [NAME | --selector=k=v,…] -o json`.
  `--selector` is equality-only (`k=v` pairs of label-safe characters), only for lists, never combined with a name (PD-062 narrows ReplicaSets and Pods to the Deployment's `matchLabels`).
- `--context C --namespace N … logs POD [-c CONTAINER] [--tail=N] [--previous] [--follow] [--timestamps]`.
- All pods of a Deployment (decision 73): `logs --selector=SEL -c CONTAINER --tail=300 --follow [--timestamps] --prefix --max-log-requests=5..20`. Verified live: one prefixed stream per pod.
- ConfigMaps and Secrets only by name, on the user's click (decisions 71, 74). Everything else is refused: other verbs, other resource types, listing Secrets, `-A`, `-w`, `--raw`, `-o yaml`,
  `--kubeconfig`, missing context or namespace, names that look like flags.

## PD-062 live status reads (decision 59)
Per bound Deployment, when its pipeline tab is showing: `get deployment NAME`, then `get replicasets --selector=…` and
`get pods --selector=…` (≈2.9 s for the approved namespace, 3/3 ready, 3 pods). HTTPRoutes, Services (only when there are routes)
and Leases are optional, cached 2 minutes per context/namespace (Leases 20 seconds, decision 102), and skipped for good when the cluster lacks the type.

## PD-064/065 logs and events (decision 60)
- `logs POD -c CONTAINER --tail=1000 --follow [--timestamps]` (no `--request-timeout`, which would cut the stream) and `logs POD -c CONTAINER --tail=1000 --previous` (with timeout). Cancelling the tab's stream kills the process; verified none remains.
- kubectl 1.36 message for an unrestarted container: `previous terminated container "C" in pod "P" not found` → NO_PREVIOUS.
- Events: one `get events -o json` per refresh in the namespace (0 events in the approved namespace at test time; 3.5 s including the Deployment/ReplicaSet/Pod reads used to collect UIDs). Matching uses `involvedObject.uid`; `series.count`/`count`, `lastTimestamp`/`series.lastObservedTime`/`eventTime` fallbacks.

## PD-068 production safety and measured load (decision 70)
**Allowlist audit.** `KubeSafetyAuditTest` runs every Kubernetes feature once through a recording kubectl:
- Settings: version, contexts and Check Access.
- Link dialog: list and verify Deployments.
- Suggestions across two namespaces.
- RUNTIME reads, full and light.
- Events, at Deployment and at pod scope.
- Logs, live and previous.

Across the whole session:
- Commands used: only `version`, `config get-contexts`, `get` and `logs`.
- Resources read: exactly the 7 allowlisted ones (Deployments, ReplicaSets, Pods, Events, Services, HTTPRoutes, Leases). No secrets.
- Every `get`/`logs` starts with `--context C --namespace N`.
- Every non-streaming call has a request timeout.
- Never used: `-w`, `-A`, `--raw`, `exec`, `auth`.

kubectl is only started from `KubectlCli`, and both `call` and `logs` refuse argv that `KubeReadOnly.allows` rejects. The kubeconfig is never written: no `use-context` and no `set-*`. No cluster-wide or namespace-listing calls are made.

**Measured reads.** Each read of `leas-ed-orchestrator` in `cp-olympus-leasedo-stable-it` was run once, sequentially, on 2026-12-17, with kubectl 1.36.1 and a cached kubelogin token:

| Read | Time | Size |
|---|---|---|
| `get deployments leas-ed-orchestrator` | 0.9–1.0 s | 11 KB |
| `get replicasets --selector=…` | 1.0–1.1 s | 147 KB (revision history) |
| `get pods --selector=…` | 1.0 s (4.2 s once) | 55 KB |
| `get httproutes…` / `services` / `leases…` | 0.8–1.1 s | 0.1 / 2.5 / 0.1 KB |
| `get events` (namespace) | 0.9 s | 28 KB |
| `get deployments` (listing for suggestions) | 0.8 s | 14 KB |

Most of each second is kubectl start-up and sign-in, not API-server work.

**Request budget per link.** These counts are asserted in `pollingStaysWithinTheMeasuredBudget`:

| Situation | Reads per minute | Transfer |
|---|---|---|
| Detail tab open | 7.5 (3 core reads every 30 s, plus routes/services/leases every 2 min) | ≈ 430 KB/min |
| Background watching (bell on) | 3 (core reads only) | ≈ 215 KB/min |
| Tab open and bell on | 7.5 (the cache is shared, so watching adds nothing) | ≈ 430 KB/min |
| Events tab open | 16 (Deployment, ReplicaSets, pods and events every 15 s, only while visible) | — |
| Suggestions | 1 listing per configured namespace, cached 5 min | — |
| Settings, Verify, Check Access, logs | Only when the user clicks | — |

Nothing reads the cluster while Kubernetes is off, while no tab is visible and no bell is on, or while monitoring is paused (background watching only).

## Namespace discovery via HNC (decision 87)
- `kubectl get ns` is forbidden; Capsule `tenants` and `subnamespaceanchors` too. HNC `hierarchyconfigurations` named `hierarchy` are readable in one's own namespaces and in the parent.
- A `cp-olympus-*` namespace → `spec.parent` = `cp-olympus-parent`; its `status.children` lists 98 `cp-olympus-*` namespaces; its parent is `runway-system` (never read).
- Listing Deployments cluster-wide is forbidden; per namespace takes about 0.8 s, so a 100-namespace scan takes about 1.5 min in the background, once per 12 h.
