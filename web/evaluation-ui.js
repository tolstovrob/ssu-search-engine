export const byId = (id) => document.getElementById(id);

export async function json(path, data) {
  const options = data === undefined ? {} : {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data),
  };
  const response = await fetch(path, options);
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || 'Ошибка сервера');
  return result;
}

export function setupJudge() {
  const field = byId('judge');
  field.value = localStorage.getItem('habr-search-judge') || 'local';
  return () => {
    const value = field.value;
    localStorage.setItem('habr-search-judge', value);
    return value;
  };
}
