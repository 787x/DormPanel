const finalStates = new Set(['observed','failed','rejected','expired','archived']);
const transient = new Set(['dispatching','received','accepted','unknown']);

export function receiptEvidence(action, body) {
  const state = body?.state;
  if (!finalStates.has(state) && !transient.has(state) && state !== 'notAccepted') return null;
  const reason = body.reason ?? null;
  let outcome = {
    dispatching:'dispatching', received:'admitted', accepted:'accepted',
    observed:'observed', failed:'failed', rejected:'rejected', expired:'expired',
    archived:'operatorClosed', unknown:'unknown', notAccepted:'notAccepted',
  }[state];
  if (state === 'accepted' && action === 'interrupt') outcome = 'awaitingEffect';
  if (state === 'accepted' && action === 'steer' && !body.effectKnown) outcome = 'awaitingEffect';
  if (state === 'received' && ['create','retry'].includes(action) && !body.target) outcome = 'awaitingEffect';
  if (state === 'failed' && ['worktreeCreate','worktreeRemove'].includes(action) &&
    reason === 'git_workspace_identity_unverified') outcome = 'unknown';
  if (reason === 'operator_closed_unknown') outcome = 'operatorClosed';
  return { state, reason, outcome, updated:Number.isSafeInteger(body.updated) && body.updated > 0 ? body.updated : null,
    settled:!['dispatching','awaitingEffect','unknown','operatorClosed','notAccepted'].includes(outcome) };
}

export function receiptCanArchive(row) {
  if (row.receiptState === 'notAccepted' || row.receiptOutcome === 'notAccepted')
    return row.settled === true && !row.priorDispatchUnconfirmed &&
      Boolean(row.dispatchAttempt) && row.receiptAttempt === row.dispatchAttempt;
  if (row.phase === 'reserved') return true;
  if (row.receiptOutcome) return row.settled === true;
  if (!row.receiptState) return row.settled === true &&
    !['interrupt','steer','worktreeCreate','worktreeRemove'].includes(row.action);
  // Old Hub versions treated every accepted receipt as settled.
  if (row.receiptState === 'failed' && ['worktreeCreate','worktreeRemove'].includes(row.action) &&
    !Object.hasOwn(row, 'receiptReason')) return false;
  if (row.receiptState === 'received' && ['create','retry'].includes(row.action)) return row.settled === true;
  return row.settled === true && receiptEvidence(row.action, {
    state:row.receiptState, reason:row.receiptReason, target:row.receiptTarget,
  })?.settled === true;
}

export function isNewReceipt(row, next) {
  const prior = row.receiptState;
  if (!prior) return true;
  if (next.state === prior && row.receiptUpdated && next.updated && next.updated < row.receiptUpdated) return false;
  if (next.state === 'notAccepted' && prior !== 'notAccepted') return false;
  if (next.state === prior && row.receiptOutcome === 'accepted' && next.outcome === 'awaitingEffect') return false;
  if (next.state === prior && row.receiptUpdated && !next.updated && row.receiptOutcome) return false;
  if (next.state === prior) return next.updated !== row.receiptUpdated ||
    next.reason !== (row.receiptReason ?? null) || next.outcome !== row.receiptOutcome;
  if (prior === 'notAccepted' || prior === 'dispatching') return true;
  if (prior === 'received' || prior === 'accepted') return finalStates.has(next.state) || next.state === 'unknown';
  if (prior === 'unknown') return next.state === 'archived' || next.state === 'observed' &&
    ['worktreeCreate','worktreeRemove'].includes(row.action);
  return prior === 'failed' && next.state === 'observed' && ['worktreeCreate','worktreeRemove'].includes(row.action);
}

export const receiptLabel = evidence => ({
  dispatching:'正在派送，结果待核对', admitted:'Bridge 已受理，任务执行结果另行核对',
  accepted:'Provider 已接受请求', awaitingEffect:'Provider 已接受请求，实际效果待确认',
  observed:'已观察到操作效果', failed:'操作明确失败', rejected:'操作被拒绝', expired:'原请求已过期',
  unknown:'外部效果未知', operatorClosed:'管理员已结束未知操作管理，外部效果仍未知',
  notAccepted:'Bridge 证明本次未接收，仍须核对原操作',
})[evidence?.outcome] ?? '结果待核对';
