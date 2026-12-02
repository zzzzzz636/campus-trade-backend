const tooLongMessage = '密码不能超过 72 字节（中文通常每字占 3 字节）';
const blankMessage = '密码不能全为空格';

function updateValidity(input) {
  if (input.value.length > 0 && !input.value.trim()) {
    input.setCustomValidity(blankMessage);
  } else if (new TextEncoder().encode(input.value).length > 72) {
    input.setCustomValidity(tooLongMessage);
  } else {
    input.setCustomValidity('');
  }
}

export function bindPasswordValidation(input) {
  input.addEventListener('input', () => updateValidity(input));
  input.addEventListener('change', () => updateValidity(input));
}

export function validateNewPassword(input) {
  updateValidity(input);
  return input.reportValidity();
}
