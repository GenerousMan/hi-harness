import { randomUUID } from 'node:crypto';
import { setTimeout as delay } from 'node:timers/promises';
import { parseArgs } from 'node:util';
import {
  pluginInstallOptions,
  pluginUninstallCommand,
  pluginUpdateCommand,
  type ChatSnapshot,
  type ConversationRun,
} from '@hi-harness/contracts';
import { clients, count, required, stringOption } from './common.js';
import {
  chatRunSteps,
  chatSteering,
  conversationOptions,
  resolveConversation,
  visibleReplies,
} from './chat.js';
import { chatProgress } from './chat-progress.js';
import { interactive } from './prompt.js';

export const defaultChatWaitSeconds = 300;

function replyFor(
  snapshot: ChatSnapshot,
  run: ConversationRun,
  messageId: string,
  appended: boolean,
) {
  const reply = visibleReplies(snapshot, run.runId, messageId).at(-1);
  // Main and Goal deliver answers through request_output. The native final
  // text can be a private closing note, not the answer shown in chat.
  if (reply?.source?.kind === 'speak') return reply.text;
  // An internal run's final text is not a reply to a user who joined mid-run.
  if (!appended && run.status === 'succeeded') {
    const final = run.messages.find(
      (item) => item.role === 'assistant' && item.phase === 'final_answer',
    );
    const text = final?.content
      .flatMap((part) => (part.type === 'text' ? [part.text] : []))
      .join('');
    if (text?.trim()) return text;
  }
  return reply?.text ?? '';
}

export async function send(args: string[]) {
  const { values } = parseArgs({
    args,
    options: {
      text: stringOption,
      json: { type: 'boolean' },
      'request-id': stringOption,
      'wait-seconds': stringOption,
      profile: stringOption,
      ...conversationOptions,
    },
  });
  const text = required(values.text, '--text');
  const requestId = required(values['request-id'] ?? randomUUID(), '--request-id');
  const waitSeconds = count(
    values['wait-seconds'] ?? String(defaultChatWaitSeconds),
    '--wait-seconds',
    0,
    3600,
  );
  const live = !values.json && waitSeconds > 0 && interactive() && process.stdout.isTTY;
  const { chat } = clients({ includeEvents: !!live });

  const conversationId = await resolveConversation(chat, values);
  const update = pluginUpdateCommand(text);
  const uninstall = pluginUninstallCommand(text);
  if (update || uninstall || pluginInstallOptions(text)) {
    const result = update
      ? await chat.updatePluginsFromChat(conversationId, text, requestId)
      : uninstall
        ? await chat.uninstallPluginFromChat(conversationId, text, requestId)
        : await chat.installPluginFromChat(conversationId, text, requestId);
    const message = result.messages.find((item) => item.clientMessageId === requestId);
    return { result: { status: 'accepted', conversationId, requestId, messageId: message?.id } };
  }
  const accepted = await chat.send(conversationId, text, requestId);
  const progress = live ? chatProgress() : undefined;
  const result = await waitForReply(
    chat,
    accepted,
    conversationId,
    requestId,
    waitSeconds,
    progress,
  );
  return { result, progress };
}

async function waitForReply(
  chat: ReturnType<typeof clients>['chat'],
  accepted: ChatSnapshot,
  conversationId: string,
  requestId: string,
  waitSeconds: number,
  progress: ReturnType<typeof chatProgress> | undefined,
) {
  const message = accepted.messages.find(
    (item) => item.role === 'user' && item.clientMessageId === requestId,
  );
  const receipt = { conversationId, requestId, messageId: message?.id };
  const hint = 'Check hh chat history --conversation ' + conversationId + ' before sending again.';
  if (!message) return { status: 'source_unconfirmed', ...receipt, hint };

  const deadline = Date.now() + waitSeconds * 1000;
  let snapshot = accepted;
  let current = message;
  for (;;) {
    // A rejected steer can become a normal queued turn. A successful steer keeps
    // the original trigger, so follow its receipt instead of the latest run.
    current = snapshot.messages.find((item) => item.id === message.id) ?? current;
    const direct = snapshot.runs
      ?.filter(({ trigger }) => trigger.kind === 'human' && trigger.messageId === message.id)
      .at(-1);
    const delivery = direct ? undefined : current.steering;
    const run =
      direct ?? (delivery && snapshot.runs?.find((item) => item.runId === delivery.runId));
    const result = {
      ...receipt,
      runId: run?.runId ?? delivery?.runId,
      steering: chatSteering(delivery),
    };
    if (!waitSeconds) return { status: 'accepted', ...result };
    // Preparation can fail before a run is allocated. Only trust a turn
    // status tied to this exact message, never the latest unrelated turn.
    if (
      !run &&
      !delivery &&
      !snapshot.runId &&
      snapshot.turnMessageId === message.id &&
      (snapshot.status === 'failed' || snapshot.status === 'cancelled')
    )
      return {
        status: snapshot.status,
        ...result,
        ...(snapshot.failureReason && { failureReason: snapshot.failureReason }),
      };
    const terminal = run && !['starting', 'running', 'awaiting_approval'].includes(run.status);
    if (delivery && delivery.receipt.status !== 'accepted') {
      if (terminal && delivery.receipt.status === 'unknown')
        return { status: 'source_unconfirmed', ...result, runStatus: run.status, hint };
    } else if (run) {
      if (!terminal || delivery) progress?.update(snapshot, run.runId, message.id, !!delivery);
      if (
        run.status === 'awaiting_approval' ||
        snapshot.userInputRequests?.some(({ runId }) => runId === run.runId)
      )
        return {
          status: run.status === 'awaiting_approval' ? run.status : 'awaiting_input',
          ...result,
          hint: 'Run hh chat pending --respond --conversation ' + conversationId,
        };
      if (terminal) {
        const detail = await chat.run(conversationId, run.runId);
        const reply = replyFor(snapshot, detail, message.id, !!delivery);
        const steps = chatRunSteps(detail);
        return {
          status: delivery && detail.status === 'succeeded' ? 'accepted' : detail.status,
          ...result,
          ...(delivery && { runStatus: detail.status, hint }),
          ...(detail.failureReason && { failureReason: detail.failureReason }),
          ...(steps.length && { steps }),
          reply,
        };
      }
    }
    const remaining = deadline - Date.now();
    if (remaining <= 0) return { status: 'timed_out', ...result, hint };
    await delay(Math.min(1000, remaining));
    snapshot = await chat.get(conversationId, 50, { paged: true, source: 'conversation' });
  }
}
