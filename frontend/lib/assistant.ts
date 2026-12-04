import { getApiBaseUrl } from "@/lib/api";

/** Limits the backend enforces (ADR 0010 §4); the widget stops the user before the server has to. */
export const MAX_MESSAGE_LENGTH = 500;
export const MAX_HISTORY_TURNS = 10;

export type AssistantRole = "USER" | "ASSISTANT";

export interface AssistantTurn {
  role: AssistantRole;
  text: string;
}

/** Public tracking data found by the `track_parcel` tool. */
export interface TrackCardData {
  found: true;
  trackingNumber: string;
  status: string;
  from: string | null;
  to: string | null;
  history: { status: string; at: string; hub?: string; attempt?: number }[];
}

/** A fee estimate found by the `estimate_fee` tool; amounts are decimal strings. */
export interface FeeCardData {
  from: string;
  to: string;
  size: "SMALL" | "MEDIUM" | "LARGE";
  chargedKg: number;
  totalFee: string;
  currency: string;
  baseFee: string;
  weightFee: string;
  sizeFee: string;
}

export type AssistantCard =
  | { tool: "track_parcel"; data: TrackCardData }
  | { tool: "estimate_fee"; data: FeeCardData }
  | { tool: "list_service_areas"; data: { areas: string[] } };

export interface AssistantAnswer {
  reply: string;
  /** True when the model could not answer and `reply` is the fixed fallback text. */
  unavailable: boolean;
  /** What the tools found, shown as cards under the reply. */
  cards?: AssistantCard[];
}

/** An error whose message is safe to show to the visitor. */
export class AssistantError extends Error {}

const REQUEST_TIMEOUT_MS = 45_000;

/**
 * Sends one message with the conversation so far. The endpoint is public, so this never sends the
 * login token: an expired token would be rejected (401) and sign the visitor out.
 */
export async function sendAssistantMessage(message: string, history: AssistantTurn[]): Promise<AssistantAnswer> {
  const base = getApiBaseUrl().replace(/\/+$/, "");
  const trimmedHistory = history
    .slice(-MAX_HISTORY_TURNS)
    .map((turn) => ({ role: turn.role, text: turn.text.slice(0, MAX_MESSAGE_LENGTH) }));
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
  let response: Response;
  try {
    response = await fetch(`${base}/api/v1/assistant/messages`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ message, history: trimmedHistory }),
      signal: controller.signal,
    });
  } catch (error) {
    if (error instanceof DOMException && error.name === "AbortError") {
      throw new AssistantError("The assistant took too long to respond. Please try again.");
    }
    throw new AssistantError("I can't reach SwiftDrop right now. Check your connection and try again.");
  } finally {
    clearTimeout(timer);
  }
  if (response.status === 429) {
    throw new AssistantError("You're sending messages too fast. Please wait a minute and try again.");
  }
  if (response.status === 400) {
    throw new AssistantError("That message could not be sent. Try a shorter one.");
  }
  if (!response.ok) {
    throw new AssistantError("The assistant is unavailable right now. Please try again in a moment.");
  }
  try {
    return (await response.json()) as AssistantAnswer;
  } catch {
    throw new AssistantError("The assistant is unavailable right now. Please try again in a moment.");
  }
}
