import type {ComponentType} from 'react';
import type {DesktopProps} from './desktopContract';

/** Each QA build binds one compiled RN module to its original Android setup revision. */
export type HomeProgram = {Program: ComponentType<DesktopProps>; scope: string; revision: number};
export const personalProgram: HomeProgram | null = null;
