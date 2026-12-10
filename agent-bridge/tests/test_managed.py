import asyncio
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from uuid import uuid4
from fastapi.testclient import TestClient

from dormpanel_agent.managed import ControlError, Execution, Managed, set_grants, share_task
from dormpanel_agent.managed_git import inspect, reconcile
from dormpanel_agent.protocol import VERSION, clock
from dormpanel_agent.server import create_app
from dormpanel_agent.store import Store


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
        return await self.managed.command(self.alice, {'operationId': operation or str(uuid4()), 'action': 'create',
                                          'workspace': 'test', 'provider': 'codex', 'title': 'Test', 'prompt': 'Hello', **extra})

    async def test_pairing_does_not_grant_control_and_creation_is_durable(self):
        with self.assertRaises(ControlError):
            await self.create()
        self.grant(self.alice)
        operation = str(uuid4())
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
        await self.managed.command(self.alice, {'operationId': str(uuid4()), 'action': 'verify', 'task': first})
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
            return await self.managed.command(client, dict(operationId=str(uuid4()), action='decide', task=task,
                 request=active['id'], fingerprint=active['fingerprint'], approve=approve) | overrides)

        with self.assertRaisesRegex(ControlError, 'unavailable or changed'):
            await decide(self.alice, True, fingerprint='invalid')
        competitors = await asyncio.gather(decide(self.alice, False), decide(self.bob, True), return_exceptions=True)
        accepted = [value for value in competitors if not isinstance(value, ControlError)]
        self.assertEqual(len(accepted), 1)
        answer, operation = await pending
        self.assertFalse(answer)
        self.managed.finish_receipt(operation[0], operation[1], 'accepted')
        self.assertEqual(self.managed.receipt(self.alice, operation[1])['state'], 'accepted')
        self.assertEqual(self.managed.task(self.alice, task)['requests'], [])
        with self.assertRaises(ControlError):
            await decide(self.alice, True)
        with self.store.tx() as db:
            event = {'id': 'native-copy', 'version': VERSION, 'type': 'task.started', 'time': clock(),
                     'order': 1, 'sessionId': 'native-session', 'turnId': 'native-turn'}
            self.assertIsNone(self.store.ingest(db, event, 'codex', 'codex', log_record=True))
            event.update(id='unmanaged-copy', sessionId='external-session')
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
            await self.managed.command(self.alice, dict(operationId=str(uuid4()), action='decide', **params))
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
        create = {'operationId': str(uuid4()), 'action': 'worktreeCreate', 'project': 'test', 'confirm': True}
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
        remove = {'operationId': str(uuid4()), 'action': 'worktreeRemove', 'workspace': path.name, 'confirm': True}
        blocked = await self.managed.command(self.alice, remove)
        self.assertEqual(blocked['state'], 'failed', blocked)
        self.assertTrue((path / 'private.txt').exists())
        (path / 'private.txt').unlink()
        removed = await self.managed.command(self.alice, remove | {'operationId': str(uuid4())})
        self.assertEqual(removed['state'], 'observed', removed)
        self.assertFalse(path.exists())
        git('config', 'include.path', 'unsafe-config')
        rejected = await self.managed.command(self.alice, create | {'operationId': str(uuid4())})
        self.assertNotEqual(rejected['state'], 'observed')
        self.assertEqual(list(worktrees.iterdir()), [])

    async def test_https_route_checks_project_and_command_receipt(self):
        device = self.store.pair(self.store.open_pairing(ack=True), 'https-device')
        headers = {'Authorization': 'Bearer ' + device['token']}
        operation = str(uuid4())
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
