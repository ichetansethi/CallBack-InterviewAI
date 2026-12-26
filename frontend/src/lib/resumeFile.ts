// The server's 400 does not say which rule failed, so the rules are checked here first.

export const MAX_RESUME_BYTES = 5 * 1024 * 1024;

const TYPES = {
  pdf: 'application/pdf',
  docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
};

/** Returns the file ready to upload, or what is wrong with it. */
export function checkResume(file: File): { file: File } | { problem: string } {
  const extension = file.name.slice(file.name.lastIndexOf('.') + 1).toLowerCase();
  if (extension !== 'pdf' && extension !== 'docx') return { problem: 'Choose a PDF or DOCX file.' };
  if (file.size === 0) return { problem: 'That file is empty.' };
  if (file.size > MAX_RESUME_BYTES) return { problem: 'That file is over 5 MB. Choose a smaller one.' };
  // The server trusts the declared type, which some systems leave blank or get wrong.
  const type = TYPES[extension];
  return { file: file.type === type ? file : new File([file], file.name, { type }) };
}
