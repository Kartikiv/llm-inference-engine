#!/usr/bin/env python3
"""
Offline max-flow validator for the LLM serving topology.

Input is optional JSON:
{
  "ingress_gbps": 10,
  "replicas": [
    {"id": "replica-0", "router_gbps": 2.5, "service_gbps": 0.8}
  ]
}

The graph is source -> router -> replicas -> sink. This is intentionally small
and dependency-free so it can run on cloud VMs without installing networkx.
"""

import json
import sys
from collections import deque
from pathlib import Path


def default_topology():
    return {
        "ingress_gbps": 10.0,
        "replicas": [
            {"id": "replica-0", "router_gbps": 2.5, "service_gbps": 0.9},
            {"id": "replica-1", "router_gbps": 2.5, "service_gbps": 0.9},
            {"id": "replica-2", "router_gbps": 2.5, "service_gbps": 0.45},
        ],
    }


def add_edge(graph, u, v, cap):
    graph.setdefault(u, {})
    graph.setdefault(v, {})
    graph[u][v] = graph[u].get(v, 0.0) + float(cap)
    graph[v].setdefault(u, 0.0)


def bfs(graph, source, sink, parent):
    parent.clear()
    parent[source] = None
    q = deque([source])
    while q:
        u = q.popleft()
        for v, cap in graph[u].items():
            if v not in parent and cap > 1e-9:
                parent[v] = u
                if v == sink:
                    return True
                q.append(v)
    return False


def max_flow(graph, source, sink):
    parent = {}
    flow = 0.0
    while bfs(graph, source, sink, parent):
        path_cap = float("inf")
        v = sink
        while v != source:
            u = parent[v]
            path_cap = min(path_cap, graph[u][v])
            v = u
        v = sink
        while v != source:
            u = parent[v]
            graph[u][v] -= path_cap
            graph[v][u] += path_cap
            v = u
        flow += path_cap
    return flow


def build_graph(topology):
    graph = {}
    add_edge(graph, "source", "router", topology.get("ingress_gbps", 10.0))
    for replica in topology.get("replicas", []):
        rid = replica["id"]
        add_edge(graph, "router", rid, replica.get("router_gbps", 1.0))
        add_edge(graph, rid, "sink", replica.get("service_gbps", 1.0))
    return graph


def main():
    topology = default_topology()
    if len(sys.argv) > 1:
        topology = json.loads(Path(sys.argv[1]).read_text())

    graph = build_graph(topology)
    flow = max_flow(graph, "source", "sink")
    router_sum = sum(r.get("router_gbps", 1.0) for r in topology["replicas"])
    service_sum = sum(r.get("service_gbps", 1.0) for r in topology["replicas"])
    bottleneck = min(
        ("ingress", topology.get("ingress_gbps", 10.0)),
        ("router_to_replica", router_sum),
        ("replica_service", service_sum),
        key=lambda item: item[1],
    )[0]

    print(json.dumps({
        "estimated_max_flow_gbps": round(flow, 3),
        "bottleneck": bottleneck,
        "ingress_gbps": topology.get("ingress_gbps", 10.0),
        "router_to_replica_gbps": round(router_sum, 3),
        "replica_service_gbps": round(service_sum, 3),
        "replicas": topology["replicas"],
    }, indent=2))


if __name__ == "__main__":
    main()
