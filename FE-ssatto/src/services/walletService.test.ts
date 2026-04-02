import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "../lib/api";
import { getWalletActivities } from "./walletService";

describe("walletService.getWalletActivities", () => {
  const originalFetch = global.fetch;

  beforeEach(() => {
    vi.useFakeTimers();
    vi.spyOn(Math, "random").mockReturnValue(0);
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
    global.fetch = originalFetch;
  });

  it("503 응답이면 지수 백오프로 최대 2회 재시도 후 성공한다", async () => {
    global.fetch = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ code: 503, message: "busy", data: null }), {
          status: 503,
          headers: { "Content-Type": "application/json", "Retry-After": "1" },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ code: 503, message: "busy", data: null }), {
          status: 503,
          headers: { "Content-Type": "application/json", "Retry-After": "1" },
        }),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            code: 200,
            message: "ok",
            data: {
              hasNext: false,
              nextCursor: null,
              activities: [],
            },
          }),
          {
            status: 200,
            headers: { "Content-Type": "application/json" },
          },
        ),
      ) as typeof fetch;

    const promise = getWalletActivities("wallet-1", "token");
    await vi.runAllTimersAsync();

    await expect(promise).resolves.toEqual({
      hasNext: false,
      nextCursor: null,
      activities: [],
    });
    expect(global.fetch).toHaveBeenCalledTimes(3);
  });

  it("400 응답이면 재시도하지 않고 즉시 실패한다", async () => {
    global.fetch = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ code: 400, message: "bad request", data: null }), {
        status: 400,
        headers: { "Content-Type": "application/json" },
      }),
    ) as typeof fetch;

    await expect(getWalletActivities("wallet-1", "token")).rejects.toBeInstanceOf(ApiError);
    expect(global.fetch).toHaveBeenCalledTimes(1);
  });
});
