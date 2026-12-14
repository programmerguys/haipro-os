import type {Answers} from './contract';

type Reply = {question: string; answer: string};
function reply(raw: unknown): Reply | null {
  if (!raw || typeof raw !== 'object') return null;
  const {question, answer} = raw as Partial<Reply>;
  if (typeof question !== 'string' || typeof answer !== 'string') return null;
  if (!question.trim() || !answer.trim() || question.length > 180 || answer.length > 420) return null;
  return {question: question.trim(), answer: answer.trim()};
}

/** The submitted reply is the only part of a generated draft sent to the next turn. */
export function recordAnswer(previous: Answers, draft: Answers): Answers | null {
  const lastAnswer = reply(draft?.lastAnswer);
  if (!lastAnswer) return null;
  const history = Array.isArray(previous.answers) ? previous.answers.map(reply) : [];
  const index = history.findIndex(item => item?.question === lastAnswer.question);
  const answers = history.slice(0, index < 0 ? history.length : index).filter(Boolean);
  if (lastAnswer.answer !== '未指定') answers.push(lastAnswer);
  return {...previous, answers, lastAnswer};
}
