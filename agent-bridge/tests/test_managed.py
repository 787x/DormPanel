import asyncio
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from uuid import UUID, uuid4
from fastapi.testclient import TestClient

from dormpanel_agent.managed import COMMAND_TTL, HISTORY_TTL, ControlError, Execution, Managed, set_grants, share_task
from dormpanel_agent.managed_git import inspect, reconcile
from dormpanel_agent.managed_providers import Codex, claude_answers, claude_questions, provider_tokens
from dormpanel_agent.protocol import VERSION, clock
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


def operation_id(now=None):
    stamp = clock() if now is None else now
    return str(UUID(int=(stamp << 80) | (7 << 76) | (uuid4().int & ((1 << 76) - 1))))

class ManagedTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.store = Store(self.root / 'agent.sqlite')
        self.alice = self.pair('alice')
        self.bob = self.pair('bob')
        self.managed = Managed(self.store, {'projects': {'test': {'root': str(self.root),
                               'useExisting': True, 'providers': ['codex']}}}, {'codex': object()})

    def pair(self, name):
        return self.store.pair(self.store.open_pairing(True), name)['clientId']

    def grant(self, client):
        set_grants(self.store, client, 'test', ['task_control', 'approval', 'session_content'])

    async def create(self, operation=None, **extra):
        return await self.managed.command(self.alice, {'operationId': operation or operation_id(), 'action': 'create',
                                          'workspace': 'test', 'provider': 'codex', 'title': 'Test', 'prompt': 'Hello', **extra})

    async def test_pairing_does_not_grant_control_and_creation_is_durable(self):
        with self.assertRaises(ControlError):
            await self.create()
        self.grant(self.alice)
        operation = operation_id()
        first = await self.create(operation)
        self.assertEqual(first, await self.create(operation))
        with self.assertRaises(ControlError):
            await self.create(operation, priority=1)
        self.grant(self.bob)
        self.assertEqual(self.managed.snapshot(self.bob)['tasks'], [])
        self.assertEqual(self.managed.task(self.alice, first['target'])['messages'][0]['text'], 'Hello')
        self.managed.recover()
        self.assertEqual(self.managed.snapshot(self.alice)['tasks'][0]['state'], 'queued')

    async def test_recovery_quarantines_in_flight_workspace(self):
        self.grant(self.alice)
        first = await self.create()
        second = await self.create(dependencies=[first['target']])
        work = self.managed.claim()
        self.assertEqual(work['id'], first['target'])
        self.managed.recover()
        self.assertIsNone(self.managed.claim())
        self.assertEqual(self.managed.task(self.alice, first['target'])['state'], 'unknown')
        self.assertEqual(self.managed.task(self.alice, second['target'])['state'], 'dependency')

    async def test_revocation_blocks_unstarted_task(self):
        self.grant(self.alice)
        await self.create()
        set_grants(self.store, self.alice, 'test', [])
        self.assertIsNone(self.managed.claim())
        self.grant(self.alice)
        self.assertEqual(self.managed.snapshot(self.alice)['tasks'][0]['state'], 'cancelled')

    async def test_authorized_project_identity_cannot_move_to_another_root(self):
        self.grant(self.alice)
        task = await self.create()
        replacement = self.root / 'unrelated'
        replacement.mkdir()
        with self.assertRaisesRegex(ValueError, 'project root changed'):
            Managed(self.store, {'projects': {'test': {'root': str(replacement), 'useExisting': True,
                    'providers': ['codex']}}}, {'codex': object()})
        self.assertEqual(self.managed.snapshot(self.alice)['tasks'][0]['id'], task['target'])

    async def test_dependency_is_rechecked_at_dispatch_and_never_caches_private_result(self):
        self.grant(self.alice)
        self.grant(self.bob)
        parent = (await self.create())['target']
        share_task(self.store, parent, self.bob, True)
        child = (await self.managed.command(self.bob, dict(operationId=operation_id(), action="create",
            workspace="test", provider="codex", title="Follow up", prompt="Child prompt", dependencies=[parent])))['target']
        share_task(self.store, parent, self.bob, False)
        with self.store.tx() as db:
            db.execute("UPDATE managed_jobs SET state='succeeded',ended=?,result='private late result' WHERE id=?",
                       (clock(), parent))
        self.assertIsNone(self.managed.claim())
        self.assertEqual(self.managed.task(self.bob, child)['reason'], 'predecessor_access_revoked')
        share_task(self.store, parent, self.bob, True)
        claimed = self.managed.claim()
        self.assertEqual(claimed["id"], child)
        self.assertNotIn("private late result", repr(claimed))
        execution = Execution(self.managed, claimed)
        self.assertIn("private late result", execution.input_prompt())
        set_grants(self.store, self.bob, "test", ["task_control"])
        self.assertEqual(execution.input_prompt(), "Child prompt")
        share_task(self.store, parent, self.bob, False)
        with self.assertRaisesRegex(ControlError, 'predecessor_access_revoked'):
            execution.input_prompt()

    async def test_existing_control_receipts_follow_current_task_share(self):
        self.grant(self.alice)
        self.grant(self.bob)
        parent = (await self.create())["target"]
        share_task(self.store, parent, self.bob, True)
        with self.store.tx() as db:
            db.execute("UPDATE managed_jobs SET state='succeeded',ended=? WHERE id=?", (clock(), parent))
        command = dict(operationId=operation_id(), action="verify", task=parent)
        original = await self.managed.command(self.bob, command)
        self.assertEqual(self.managed.receipts(self.bob)["items"], [original])
        share_task(self.store, parent, self.bob, False)
        self.assertEqual(self.managed.receipts(self.bob)["items"], [])
        with self.assertRaises(ControlError):
            await self.managed.command(self.bob, command)
        with self.assertRaises(ControlError):
            self.managed.receipt(self.bob, command["operationId"])

    async def test_capacity_prune_keeps_dependencies_isolated_work_and_command_window(self):
        self.grant(self.alice)
        host = self.store.host
        now = clock()
        with patch("dormpanel_agent.managed.MAX_RECEIPTS", 4):
            old = operation_id(now)
            first = (await self.create(old))['target']
            second = (await self.create(dependencies=[first]))['target']
            with self.assertRaisesRegex(ControlError, "command budget"):
                await self.create()
            cancelled = await self.managed.command(self.alice, dict(operationId=operation_id(), action="cancel", task=second))
            self.assertEqual(cancelled["state"], "observed")
            with self.store.tx() as db:
                db.execute("UPDATE managed_jobs SET state='succeeded',ended=? WHERE id=?", (now, first))
                Managed.prune(db, now + HISTORY_TTL + 5_000)
                self.assertIsNotNone(db.execute("SELECT 1 FROM managed_jobs WHERE id=?", (first,)).fetchone())
                Managed.prune(db, now + HISTORY_TTL + 5_000)
                self.assertIsNone(db.execute("SELECT 1 FROM managed_jobs WHERE id=?", (first,)).fetchone())
            with self.assertRaisesRegex(ControlError, "operation_window_closed"):
                await self.create(old)
            later = now + HISTORY_TTL + 5_000
            with patch("dormpanel_agent.managed.clock", return_value=later):
                self.assertEqual((await self.create(operation_id(later)))["state"], "received")
        self.assertEqual(self.store.host, host)

    async def test_queued_page_includes_every_authorized_row_and_excludes_other_owners(self):
        self.grant(self.alice)
        self.grant(self.bob)
        with patch.object(self.managed, "rate"):
            jobs = {(await self.create())['target'] for _ in range(71)}
        cursor = None
        while True:
            page = self.managed.page(self.alice, group="queue", before=cursor, limit=19)
            self.assertEqual(page["total"], 71)
            for item in page["items"]:
                jobs.remove(item["id"])
            cursor = page["next"]
            if cursor is None:
                break
        self.assertFalse(jobs)
        self.assertEqual(self.managed.page(self.bob, group="queue")["items"], [])

    async def test_wait_and_provider_evidence_refresh_without_duplicate_alerts(self):
        self.grant(self.alice)
        self.store.managed_enabled = True
        task = (await self.create())['target']
        execution = Execution(self.managed, self.managed.claim())
        execution.started('native-session', 'native-turn')
        now = clock()
        inquiry = asyncio.create_task(execution.ask('native-question', 'permission', {'type':'fixture','canApprove':True}))
        await asyncio.sleep(0)
        with patch("dormpanel_agent.store.clock", return_value=now+130_000):
            self.store.sweep_activity()
            snapshot = self.store.snapshot(self.alice)
            self.assertTrue(snapshot['tasks'][0]['fresh'])
            self.assertEqual(len(snapshot['alerts']), 1)
        execution.end_request('native-question', False)
        await asyncio.gather(inquiry, return_exceptions=True)
        with patch("dormpanel_agent.store.clock", return_value=now+270_000):
            self.store.sweep_activity()
            self.assertFalse(self.store.snapshot(self.alice)['tasks'][0]['fresh'])
        with patch("dormpanel_agent.managed.clock", return_value=now+271_000):
            execution.activity("Visible response")
        with patch("dormpanel_agent.store.clock", return_value=now+271_000):
            self.assertTrue(self.store.snapshot(self.alice)['tasks'][0]['fresh'])
        self.assertIn("Visible response", str(self.managed.task(self.alice, task)["messages"]))

    async def test_provider_write_loss_and_revocation_reconcile_original_decision(self):
        class Peer:
            thread, turn = "native-session", "native-turn"
            ready = asyncio.Event()
            release = asyncio.Event()
            sent = []
            fail = True

            async def send(self, message, before, serialize):
                self.ready.set()
                await self.release.wait()
                with serialize() as db:
                    before(db)
                    self.sent.append(message)
                if self.fail:
                    raise OSError("fixture lost provider acknowledgement")

        self.grant(self.alice)
        task = (await self.create())["target"]
        execution = Execution(self.managed, self.managed.claim())
        execution.started('native-session', 'native-turn')
        adapter = Codex(None, False, True)
        for revoke in (False, True):
            peer = Peer()
            peer.ready, peer.release, peer.sent, peer.fail = asyncio.Event(), asyncio.Event(), [], not revoke
            worker = asyncio.create_task(adapter.server_request(peer, execution, 42,
                "item/commandExecution/requestApproval", {"threadId": peer.thread, "turnId": peer.turn,
                    "command":"fixture only", "cwd": str(self.root),
                    "availableDecisions": ["accept", {"acceptWithExecpolicyAmendment": {}}, "cancel"],
                    "proposedExecpolicyAmendment": ["fixture"]}, {}))
            await asyncio.sleep(0)
            request = self.managed.task(self.alice, task)["requests"][0]
            receipt = await self.managed.command(self.alice, dict(operationId=operation_id(), action="decide",
                task=task, request=request["id"], fingerprint=request["fingerprint"], approve=True))
            await peer.ready.wait()
            self.assertEqual(receipt["state"], "dispatching")
            self.assertEqual(self.managed.task(self.alice, task)["state"], "waiting")
            if revoke:
                set_grants(self.store, self.alice, "test", ["task_control"])
            peer.release.set()
            await asyncio.gather(worker, return_exceptions=True)
            execution.end_request(42, revoke)
            self.assertEqual(len(peer.sent), 1)
            self.assertEqual(peer.sent[0]["result"], {"decision": "cancel" if revoke else "accept"})
            self.grant(self.alice)
            self.assertEqual(self.managed.receipt(self.alice, receipt["operationId"])["state"],
                             "failed" if revoke else "unknown")
            self.assertFalse(self.managed.task(self.alice, task)["requests"])

    def test_claude_usage_keeps_unknown_and_partial_values(self):
        fields = ("input_tokens", "output_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")
        self.assertEqual(provider_tokens({}, fields), (None, False))
        self.assertEqual(provider_tokens({"input_tokens": 70, "output_tokens": 8}, fields), (78, True))
        self.assertEqual(provider_tokens(dict(zip(fields, (70, 8, 200, 30))), fields), (308, False))

    def test_claude_official_question_fields_keep_unambiguous_options_and_custom_text(self):
        raw = {"questions": [
            {"question": "Pick one", "options": [{"label": "A", "description": "The A option"},
                                                   {"label": "B", "description": "The B option"}], "multiSelect": False},
            {"question": "Pick several", "options": [{"label": "One, two", "description": "A comma"},
            {"label": "Three", "description": "An extra option"}], "multiSelect": True},
        ]}
        questions = claude_questions(raw)
        self.assertEqual(questions[0]["details"][0]["description"], "The A option")
        values = Managed.answers(questions, {"0": ["Free response"], "1": ["One, two", "Three"]})
        self.assertEqual(claude_answers(raw, questions, values)["answers"],
                         {"Pick one": "Free response", "Pick several": ["One, two", "Three"]})
        self.assertIsNone(Managed.answers(questions, None))
        raw["questions"].append(raw["questions"][0])
        self.assertIsNone(claude_questions(raw))

    async def test_codex_usage_uses_cumulative_samples_for_only_the_current_turn(self):
        class Peer:
            thread, turn = "thread", "turn"

            def __init__(self, rows):
                self.rows = iter(rows)

            async def next_frame(self):
                return next(self.rows)

        class Activity:
            def __init__(self, resumed):
                self.job = {"native": "thread" if resumed else None}

            def activity(self):
                pass

        def event(total, last, turn="turn"):
            return {"method": "thread/tokenUsage/updated", "params": {"threadId": "thread", "turnId": turn,
                "tokenUsage": {"total": {"totalTokens": total}, "last": {"totalTokens": last}}}}
        stop = {"method": "turn/completed", "params": {"threadId": "thread",
                "turn": {"id": "turn", "status": "completed"}}}
        adapter = Codex(None, False, False)
        rows = [event(900, 10, "prior"), event(10, 10), event(30, 20), event(30, 20), event(10, 10), stop]
        self.assertEqual((await adapter.consume(Peer(rows), Activity(False)))[2], (30, False))
        rows = [event(900, 10, "prior"), event(920, 20), event(960, 40), event(920, 20), stop]
        self.assertEqual((await adapter.consume(Peer(rows), Activity(True)))[2], (60, True))

    async def test_priority_parallel_workspace_lock_and_verified_dependency(self):
        second_root = self.root / 'two'
        third_root = self.root / 'three'
        source_root = self.root / 'one'
        for path in (source_root, second_root, third_root):
            path.mkdir()
        projects = {name: {'root': str(path), 'useExisting': True, 'providers': ['codex', 'claude']}
                    for name, path in [('test', source_root), ('two', second_root), ('three', third_root)]}
        self.managed = Managed(self.store, {'projects': projects, 'parallel': 2}, {'codex': object(), 'claude': object()})
        self.grant(self.alice)
        for name in ('two', 'three'):
            set_grants(self.store, self.alice, name, ['task_control'])
        slow = (await self.create(priority=-1))['target']
        first = (await self.create(priority=4))['target']
        next_task = (await self.create(provider='claude', priority=5,
            dependencies=[first], dependencyMode='verified'))['target']
        other_codex = (await self.create(workspace='two', priority=2))['target']
        other_claude = (await self.create(workspace='three', provider='claude', priority=1))['target']
        self.assertEqual(self.managed.claim()['id'], first)
        self.assertEqual(self.managed.claim()['id'], other_claude)
        self.assertIsNone(self.managed.claim())
        with self.store.tx() as db:
            db.execute("UPDATE managed_jobs SET state='succeeded',ended=? WHERE id IN (?,?)",
                       (clock(), first, other_claude))
        self.assertEqual(self.managed.claim()['id'], other_codex)
        self.assertEqual(self.managed.task(self.alice, next_task)['state'], 'dependency')
        await self.managed.command(self.alice, {'operationId': operation_id(), 'action': 'verify', 'task': first})
        self.assertEqual(self.managed.claim()['id'], next_task)
        self.assertNotEqual(self.managed.task(self.alice, slow)['state'], 'running')

    async def test_concurrent_decisions_are_bound_to_live_request_and_hidden_from_observe(self):
        self.grant(self.alice)
        self.grant(self.bob)
        task = (await self.create())['target']
        share_task(self.store, task, self.bob, True)
        execution = Execution(self.managed, self.managed.claim())
        execution.started('native-session', 'native-turn')
        context = {'type': 'command', 'command': 'private-fixture-string', 'canApprove': True}
        pending = asyncio.create_task(execution.ask(7, 'permission', context))
        await asyncio.sleep(0)
        first = self.managed.task(self.bob, task)
        self.assertEqual(first['state'], 'waiting')
        self.assertEqual(first['observation'], self.store.snapshot(self.alice)['tasks'][0]['taskId'])
        self.assertNotIn(context['command'], json.dumps(self.store.snapshot(self.bob)))
        self.assertNotIn("Hello", json.dumps(self.store.snapshot(self.bob)))
        active = first['requests'][0]

        async def decide(client, approve, **overrides):
            return await self.managed.command(client, dict(operationId=operation_id(), action='decide', task=task,
                 request=active['id'], fingerprint=active['fingerprint'], approve=approve) | overrides)

        with self.assertRaisesRegex(ControlError, 'unavailable or changed'):
            await decide(self.alice, True, fingerprint='invalid')
        competitors = await asyncio.gather(decide(self.alice, False), decide(self.bob, True), return_exceptions=True)
        accepted = [value for value in competitors if not isinstance(value, ControlError)]
        self.assertEqual(len(accepted), 1)
        answer, operation = await pending
        self.assertFalse(answer)
        self.assertEqual(self.managed.receipt(self.alice, operation[1])['state'], 'dispatching')
        self.assertEqual(self.managed.task(self.alice, task)['state'], 'waiting')
        self.assertFalse(execution.reply_value(7, answer, operation))
        execution.end_request(7, True)
        self.assertEqual(self.managed.receipt(self.alice, operation[1])['state'], 'accepted')
        self.assertEqual(self.managed.task(self.alice, task)['requests'], [])
        with self.assertRaises(ControlError):
            await decide(self.alice, True)
        with self.store.tx() as db:
            event = {'id': 'native-copy', 'version': VERSION, 'type': 'task.started', 'time': clock(),
                     'order': 1, 'sessionId': 'native-session', 'turnId': 'native-turn'}
            self.assertIsNone(self.store.ingest(db, event, 'codex', 'codex', log_record=True))
            event.update(id='unmanaged-copy', turnId='external-turn')
            self.assertIsNotNone(self.store.ingest(db, event, 'codex', 'codex', log_record=True))

    async def test_expired_or_restarted_request_and_category_are_not_reusable(self):
        self.grant(self.alice)
        task = (await self.create())['target']
        execution = Execution(self.managed, self.managed.claim())
        execution.started('native-session', 'native-turn')
        wait = asyncio.create_task(execution.ask('same-rpc-id', 'input', {'questions': [
            {'id': 'one', 'text': 'Pick an option', 'options': ['a','b'], 'multiple': False}]}))
        await asyncio.sleep(0)
        active = self.managed.task(self.alice, task)['requests'][0]
        params = dict(task=task, request=active['id'], fingerprint=active['fingerprint'], approve=True)
        with self.assertRaisesRegex(ControlError, 'category'):
            await self.managed.command(self.alice, dict(operationId=operation_id(), action='decide', **params))
        self.managed.recover()
        self.assertEqual(self.managed.task(self.alice, task)['requests'], [])
        wait.cancel()
        await asyncio.gather(wait, return_exceptions=True)
        self.assertEqual(self.managed.task(self.alice, task)['state'], 'unknown')

    @unittest.skipUnless(shutil.which('git'), 'Git required')
    async def test_worktree_uses_real_git_and_preserves_local_files(self):
        repo, worktrees = self.root / 'source', self.root / 'worktrees'
        repo.mkdir()
        worktrees.mkdir()
        def git(*args):
            return subprocess.run(['git', '-C', str(repo), *args], check=True, capture_output=True).stdout
        git('init', '-b', 'main')
        (repo / 'tracked.txt').write_text('base', encoding='ascii')
        (repo / 'secret.txt').write_text('base', encoding='ascii')
        git('add', 'tracked.txt', 'secret.txt')
        git('-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', 'commit', '-m', 'fixture')
        settings = {'projects': {'test': {'root': str(repo), 'worktrees': str(worktrees),
                    'providers': ['codex'], 'base': 'main', 'allowDiff': True, 'diffPaths': ['tracked.txt']}}}
        self.managed = Managed(self.store, settings, {'codex': object()})
        set_grants(self.store, self.alice, 'test', ['task_control', 'git_write'])
        create = {'operationId': operation_id(), 'action': 'worktreeCreate', 'project': 'test', 'confirm': True}
        result = await self.managed.command(self.alice, create)
        self.assertEqual(result['state'], 'observed', result)
        self.assertEqual(result, await self.managed.command(self.alice, create))
        self.assertEqual(len(list(worktrees.iterdir())), 1)
        path = worktrees / result['target']
        self.assertEqual((path / 'tracked.txt').read_text(), 'base')
        with self.store.tx() as db:
            db.execute("UPDATE managed_workspaces SET state='creating' WHERE id=?", (path.name,))
            db.execute("UPDATE managed_receipts SET state='dispatching' WHERE id=?", (create['operationId'],))
        self.managed.recover()
        self.assertEqual(self.managed.receipt(self.alice, create['operationId'])['state'], 'unknown')
        await asyncio.to_thread(reconcile, self.managed)
        self.assertEqual(self.managed.receipt(self.alice, create['operationId'])['state'], 'observed')
        with self.assertRaises(ControlError):
            inspect(self.managed, self.alice, path.name, diff=True)
        set_grants(self.store, self.alice, 'test', ['task_control', 'git_write', 'session_content'])
        (path / 'tracked.txt').write_text('visible', encoding='ascii')
        (path / 'secret.txt').write_text('hidden fixture', encoding='ascii')
        diff = inspect(self.managed, self.alice, path.name, diff=True)['diff']
        self.assertIn('visible', diff)
        self.assertNotIn('hidden fixture', diff)
        (path / 'tracked.txt').write_text('base', encoding='ascii')
        (path / 'secret.txt').write_text('base', encoding='ascii')
        (path / 'private.txt').write_text('do not remove', encoding='ascii')
        remove = {'operationId': operation_id(), 'action': 'worktreeRemove', 'workspace': path.name, 'confirm': True}
        blocked = await self.managed.command(self.alice, remove)
        self.assertEqual(blocked['state'], 'failed', blocked)
        self.assertTrue((path / 'private.txt').exists())
        (path / 'private.txt').unlink()
        removed = await self.managed.command(self.alice, remove | {'operationId': operation_id()})
        self.assertEqual(removed['state'], 'observed', removed)
        self.assertFalse(path.exists())
        git('config', 'include.path', 'unsafe-config')
        rejected = await self.managed.command(self.alice, create | {'operationId': operation_id()})
        self.assertNotEqual(rejected['state'], 'observed')
        self.assertEqual(list(worktrees.iterdir()), [])

    async def test_https_route_checks_project_and_command_receipt(self):
        device = self.store.pair(self.store.open_pairing(ack=True), 'https-device')
        headers = {'Authorization': 'Bearer ' + device['token']}
        operation = operation_id()
        payload = dict(operationId=operation, action='create', workspace='test', provider='codex',
                       title='HTTPS intent', prompt='isolated private prompt')
        app = create_app(self.store, managed=self.managed)
        with TestClient(app, base_url='https://testserver') as client:
            self.assertEqual(client.get('/v1/control', headers=headers).json()['projects'], [])
            self.assertEqual(client.post('/v1/control/commands', headers=headers, json=payload).status_code, 403)
            self.assertEqual(client.post('/v1/control/commands', headers=headers | {'origin': 'https://other.invalid'},
                                         json=payload).status_code, 403)
            set_grants(self.store, device['clientId'], 'test', ['task_control'])
            response = client.post('/v1/control/commands', headers=headers, json=payload)
            self.assertEqual(response.status_code, 200)
            receipt = client.get('/v1/control/receipts/' + operation, headers=headers)
            self.assertEqual(receipt.json()['target'], response.json()['target'])
            self.assertNotIn(payload['prompt'], client.get('/v1/snapshot', headers=headers).text)
            detail = client.get('/v1/control/tasks/' + receipt.json()['target'], headers=headers)
            self.assertEqual(detail.json()['messages'], [])
