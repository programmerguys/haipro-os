/** The workspace's projects (hooks/projectsClient) and the Tasks of the open conversation, on the device gateway. */
import {useEffect, useState, useSyncExternalStore} from 'react';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {callAgent, gatewayLoad} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {ProjectsStore, type ProjectsSnapshot} from './projectsClient';
import type {ProjectTaskSummary} from '../model/projects';

const LOCAL_PROJECTS = 'taku.projects.local.v1';
let shared: ProjectsStore | null = null;

export function projectsStore(): ProjectsStore {
  return shared ??= new ProjectsStore(
    (op, fields) => retryWhileBusy(() => callAgent('projects', {op, ...fields})),
    {read: () => AsyncStorage.getItem(LOCAL_PROJECTS), write: json => AsyncStorage.setItem(LOCAL_PROJECTS, json)});
}

/** The list, read whenever [active] turns on, and again each time [again] does (the sidebar opens). */
export function useProjects(active: boolean, again = false): ProjectsSnapshot {
  const store = projectsStore();
  useEffect(() => { if (active) void store.refresh(); }, [active, again, store]);
  return useSyncExternalStore(store.subscribe, store.snapshot);
}

/**
 * The Tasks of one project ([projectId]) or of none (null, TAKU's single chat), read while [active] and again every
 * [pollMs] while any of them is open. Empty on a system without projects.
 */
export function useProjectTasks(projectId: string | null, active: boolean, pollMs = 8000): readonly ProjectTaskSummary[] {
  const store = projectsStore();
  const [tasks, setTasks] = useState<{key: string; rows: readonly ProjectTaskSummary[]}>({key: '', rows: []});
  const key = projectId ?? '';
  useEffect(() => {
    if (!active) return;
    let current = true, timer: ReturnType<typeof setTimeout> | null = null;
    const read = async () => {
      await gatewayLoad.quiet();
      const rows = await store.tasks(projectId);
      if (!current) return;
      setTasks({key, rows});
      if (rows.some(row => row.status === 'running' || row.status === 'queued' || row.status === 'needsYou')) timer = setTimeout(() => { void read(); }, pollMs);
    };
    void read();
    return () => { current = false; if (timer) clearTimeout(timer); };
  }, [active, key, projectId, pollMs, store]);
  return tasks.key === key ? tasks.rows : [];
}
