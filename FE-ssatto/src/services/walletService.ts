import { ApiError, getJson, postJson } from "../lib/api";

export interface RegisterWalletRequest {
  address: string;
  nickname?: string;
  walletColor?: string;
  grantOnboardingReward?: boolean;
}

export interface RegisterWalletResponse {
  address: string;
  nickname: string | null;
  walletColor: string;
  createdAt: string;
  onboardingRewardGranted: boolean;
  onboardingRewardTxId: string | null;
  onboardingRewardPotAmount: number;
}

export interface WalletSummary {
  address: string;
  nickname: string | null;
  walletColor: string;
  jackBalance: number;
  potBalance: number;
  createdAt: string;
}

interface WalletListResponse {
  wallets: WalletSummary[];
}

export interface WalletActivityItem {
  activityId: number;
  type: "WALLET_CREATED" | "EXCHANGE" | "LOTTO_COMMIT" | "LOTTO_CLAIM" | "MINING" | "TRANSFER";
  description: string;
  txId: string | null;
  jackAmount: number | null;
  potAmount: number | null;
  createdAt: string;
}

export interface WalletActivityPage {
  hasNext: boolean;
  nextCursor: number | null;
  activities: WalletActivityItem[];
}

export interface WalletUtxo {
  txId: string;
  vout: number;
  address: string;
  jackAmount: number;
  assets: Record<string, number>;
  confirmations: number;
  coinbase: boolean;
}

interface WalletUtxoListResponse {
  utxos: WalletUtxo[];
}

export function registerWallet(request: RegisterWalletRequest) {
  return postJson<RegisterWalletResponse, RegisterWalletRequest>("/v1/wallet", request);
}

export function getWallets(addresses: string[]) {
  const query = encodeURIComponent(addresses.join(","));
  return getJson<WalletListResponse>(`/v1/wallet?addresses=${query}`);
}

export function getWalletActivities(
  address: string,
  token?: string,
  cursor?: number | null,
  size = 20,
  type?: WalletActivityItem["type"] | "ALL",
  signal?: AbortSignal,
) {
  const params = new URLSearchParams({
    size: String(size),
  });

  if (cursor != null) {
    params.set("lastActivityId", String(cursor));
  }
  if (type && type !== "ALL") {
    params.set("type", type);
  }

  const path = `/v1/wallet/${encodeURIComponent(address)}/activities?${params.toString()}`;
  return getWalletActivitiesWithRetry(path, signal, token);
}

export function getWalletUtxos(address: string, token: string) {
  return getJson<WalletUtxoListResponse>(`/v1/wallet/${encodeURIComponent(address)}/utxos`, undefined, token);
}

const WALLET_READ_MAX_RETRIES = 2;
const WALLET_READ_RETRYABLE_STATUS = new Set([429, 503]);
const WALLET_READ_BASE_DELAY_MS = 300;
const WALLET_READ_JITTER_MS = 100;

async function getWalletActivitiesWithRetry(
  path: string,
  signal?: AbortSignal,
  token?: string,
): Promise<WalletActivityPage> {
  let attempt = 0;

  while (true) {
    throwIfAborted(signal);

    try {
      return await getJson<WalletActivityPage>(path, signal, token);
    } catch (error) {
      if (!shouldRetryWalletActivities(error, attempt, signal)) {
        throw error;
      }

      const delayMs = calculateRetryDelayMs(error, attempt);
      await sleepWithAbort(delayMs, signal);
      attempt += 1;
    }
  }
}

function shouldRetryWalletActivities(
  error: unknown,
  attempt: number,
  signal?: AbortSignal,
): error is ApiError {
  if (signal?.aborted) {
    return false;
  }

  if (!(error instanceof ApiError)) {
    return false;
  }

  if (!WALLET_READ_RETRYABLE_STATUS.has(error.status)) {
    return false;
  }

  return attempt < WALLET_READ_MAX_RETRIES;
}

function calculateRetryDelayMs(error: ApiError, attempt: number): number {
  const retryAfterMs = (error.retryAfterSeconds ?? 0) * 1000;
  const exponentialDelayMs = WALLET_READ_BASE_DELAY_MS * (2 ** attempt);
  const jitterMs = Math.floor(Math.random() * WALLET_READ_JITTER_MS);
  return Math.max(retryAfterMs, exponentialDelayMs) + jitterMs;
}

function throwIfAborted(signal?: AbortSignal) {
  if (signal?.aborted) {
    throw new DOMException("The operation was aborted.", "AbortError");
  }
}

function sleepWithAbort(delayMs: number, signal?: AbortSignal): Promise<void> {
  if (!signal) {
    return new Promise((resolve) => globalThis.setTimeout(resolve, delayMs));
  }

  if (signal.aborted) {
    throwIfAborted(signal);
  }

  return new Promise((resolve, reject) => {
    const timeoutId = globalThis.setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, delayMs);

    const onAbort = () => {
      globalThis.clearTimeout(timeoutId);
      signal.removeEventListener("abort", onAbort);
      reject(new DOMException("The operation was aborted.", "AbortError"));
    };

    signal.addEventListener("abort", onAbort, { once: true });
  });
}
