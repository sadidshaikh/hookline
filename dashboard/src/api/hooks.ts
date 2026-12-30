import { keepPreviousData, useInfiniteQuery, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api, body, isStatus, type Schemas } from "./client";

/**
 * One hook per API route the pages use (docs/08 §2). Lists refresh every 5 s while the tab is visible; anything
 * still in flight (a delivery pending or retrying) refreshes every 2 s. Changes invalidate what they affect.
 */
export type App = Schemas["Application"];
export type Endpoint = Schemas["Endpoint"];
export type Delivery = Schemas["Delivery"];
export type Attempt = Schemas["Attempt"];
export type EventSummary = Schemas["EventSummary"];
export type HourStats = Schemas["HourStats"];
export type DeliveryStatus = Delivery["status"];

const LIST_REFRESH = 5_000;
const PAGE = 50;

type Page<T> = { data: T[]; nextCursor?: string | null };
const pageOptions = {
  initialPageParam: undefined as string | undefined,
  getNextPageParam: <T,>(last: Page<T>) => last.nextCursor ?? undefined,
  refetchInterval: LIST_REFRESH,
  placeholderData: keepPreviousData,
};

export function flatten<T>(pages: Page<T>[] | undefined): T[] {
  return pages?.flatMap((p) => p.data) ?? [];
}

// ---- Applications ----

export function useApps() {
  return useInfiniteQuery({
    queryKey: ["apps"],
    queryFn: ({ pageParam }) => body(api.GET("/v1/apps", { params: { query: { limit: PAGE, cursor: pageParam } } })),
    ...pageOptions,
  });
}

export function useApp(appUid: string) {
  return useQuery({
    queryKey: ["app", appUid],
    queryFn: () => body(api.GET("/v1/apps/{appUid}", { params: { path: { appUid } } })),
  });
}

export function useCreateApp() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: { uid: string; name: string }) => body(api.POST("/v1/apps", { body: input })),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["apps"] }),
  });
}

// ---- Endpoints ----

export function useEndpoints(appUid: string) {
  return useInfiniteQuery({
    queryKey: ["endpoints", appUid],
    queryFn: ({ pageParam }) =>
      body(
        api.GET("/v1/apps/{appUid}/endpoints", {
          params: { path: { appUid }, query: { limit: PAGE, cursor: pageParam } },
        }),
      ),
    ...pageOptions,
  });
}

export function useEndpoint(endpointId: string | undefined) {
  return useQuery({
    queryKey: ["endpoint", endpointId],
    queryFn: () => body(api.GET("/v1/endpoints/{endpointId}", { params: { path: { endpointId: endpointId! } } })),
    enabled: !!endpointId,
    // An endpoint that was deleted since is shown as such, not retried.
    retry: (failures, error) => !isStatus(error, 404) && failures < 3,
  });
}

export function useEndpointStats(endpointId: string, hours = 24) {
  return useQuery({
    placeholderData: keepPreviousData,
    queryKey: ["endpointStats", endpointId, hours],
    queryFn: () =>
      body(api.GET("/v1/endpoints/{endpointId}/stats", { params: { path: { endpointId }, query: { hours } } })),
    refetchInterval: LIST_REFRESH,
  });
}

export type CreateEndpointInput = Schemas["CreateEndpointRequest"];

export function useCreateEndpoint(appUid: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CreateEndpointInput) =>
      body(api.POST("/v1/apps/{appUid}/endpoints", { params: { path: { appUid } }, body: input })),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["endpoints", appUid] }),
  });
}

export type UpdateEndpointInput = {
  url?: string;
  eventTypes?: string[];
  rateLimitPerSec?: number;
  status?: "active" | "disabled";
};

export function useUpdateEndpoint(endpointId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: UpdateEndpointInput) =>
      body(api.PATCH("/v1/endpoints/{endpointId}", { params: { path: { endpointId } }, body: input })),
    onSuccess: (endpoint) => {
      qc.setQueryData(["endpoint", endpointId], endpoint);
      return qc.invalidateQueries({ queryKey: ["endpoints", endpoint.appUid] });
    },
  });
}

export function useDeleteEndpoint(endpointId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: () => body(api.DELETE("/v1/endpoints/{endpointId}", { params: { path: { endpointId } } })),
    onSuccess: () => {
      qc.removeQueries({ queryKey: ["endpoint", endpointId] });
      return qc.invalidateQueries({ queryKey: ["endpoints"] });
    },
  });
}

export function useEndpointDeliveries(endpointId: string, status: DeliveryStatus | undefined) {
  return useInfiniteQuery({
    queryKey: ["endpointDeliveries", endpointId, status ?? "all"],
    queryFn: ({ pageParam }) =>
      body(
        api.GET("/v1/endpoints/{endpointId}/deliveries", {
          params: { path: { endpointId }, query: { status, limit: PAGE, cursor: pageParam } },
        }),
      ),
    ...pageOptions,
  });
}

/**
 * Replays every dead delivery since a time. The API takes up to 10,000 per call and returns a cursor for the rest,
 * so this keeps calling until there is none, and reports the total.
 */
export function useReplayEndpoint(endpointId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (since: string) => {
      let replayed = 0;
      let cursor: string | undefined;
      do {
        const page = await body(
          api.POST("/v1/endpoints/{endpointId}/replay", {
            params: { path: { endpointId }, query: { since, cursor } },
          }),
        );
        replayed += page.replayed;
        cursor = page.nextCursor ?? undefined;
      } while (cursor);
      return replayed;
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ["endpointDeliveries", endpointId] }),
  });
}

// ---- Events ----

export type EventFilter = { eventType?: string; after?: string; before?: string };

export function useEvents(appUid: string, filter: EventFilter) {
  return useInfiniteQuery({
    queryKey: ["events", appUid, filter],
    queryFn: ({ pageParam }) =>
      body(
        api.GET("/v1/apps/{appUid}/events", {
          params: { path: { appUid }, query: { ...filter, limit: PAGE, cursor: pageParam } },
        }),
      ),
    ...pageOptions,
  });
}

/**
 * History is written a moment after an event is accepted, so a just-sent event can be 404 for up to a second or
 * two: 404 is retried a few times before it is shown.
 */
const waitForHistory = {
  retry: (failures: number, error: unknown) => (isStatus(error, 404) ? failures < 6 : failures < 3),
  retryDelay: 1_000,
};

export function useEvent(eventId: string) {
  return useQuery({
    queryKey: ["event", eventId],
    queryFn: () => body(api.GET("/v1/events/{eventId}", { params: { path: { eventId } } })),
    ...waitForHistory,
  });
}

export function useEventDeliveries(eventId: string) {
  return useQuery({
    queryKey: ["eventDeliveries", eventId],
    queryFn: () => body(api.GET("/v1/events/{eventId}/deliveries", { params: { path: { eventId } } })),
    ...waitForHistory,
    refetchInterval: (q) => (q.state.data?.data.some(inFlight) ? 2_000 : LIST_REFRESH),
  });
}

export type SendEventInput = Schemas["SendEventRequest"];

export function useSendEvent(appUid: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: SendEventInput) =>
      body(api.POST("/v1/apps/{appUid}/events", { params: { path: { appUid } }, body: input })),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["events", appUid] }),
  });
}

// ---- Deliveries ----

export function inFlight(d: { status: DeliveryStatus }): boolean {
  return d.status === "pending" || d.status === "retrying";
}

export function useDelivery(deliveryId: string) {
  return useQuery({
    queryKey: ["delivery", deliveryId],
    queryFn: () => body(api.GET("/v1/deliveries/{deliveryId}", { params: { path: { deliveryId } } })),
    refetchInterval: (q) => (q.state.data && inFlight(q.state.data) ? 2_000 : LIST_REFRESH),
  });
}

export function useAttempts(deliveryId: string, live: boolean) {
  return useQuery({
    queryKey: ["attempts", deliveryId],
    queryFn: () => body(api.GET("/v1/deliveries/{deliveryId}/attempts", { params: { path: { deliveryId } } })),
    refetchInterval: live ? 2_000 : LIST_REFRESH,
  });
}

export function useReplayDelivery(deliveryId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: () => body(api.POST("/v1/deliveries/{deliveryId}/replay", { params: { path: { deliveryId } } })),
    onSuccess: () =>
      Promise.all([
        qc.invalidateQueries({ queryKey: ["delivery", deliveryId] }),
        qc.invalidateQueries({ queryKey: ["attempts", deliveryId] }),
        qc.invalidateQueries({ queryKey: ["endpointDeliveries"] }),
        qc.invalidateQueries({ queryKey: ["eventDeliveries"] }),
      ]),
  });
}

// ---- Overview ----

export function useTenantStats(hours: number) {
  return useQuery({
    queryKey: ["tenantStats", hours],
    queryFn: () => body(api.GET("/v1/stats", { params: { query: { hours } } })),
    refetchInterval: LIST_REFRESH,
    placeholderData: keepPreviousData,
  });
}
