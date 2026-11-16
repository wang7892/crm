<script setup lang="ts">
  import { ref } from 'vue';

  type Rating = 'CORRECT' | 'PARTIAL' | 'INCORRECT';

  const selectedRating = ref<Rating | null>(null);
  const options: { value: Rating; label: string; icon: string }[] = [
    { value: 'CORRECT', label: '回答正确', icon: 'm8 12 3 3 5-6' },
    { value: 'PARTIAL', label: '部分正确', icon: 'M8 12h8' },
    { value: 'INCORRECT', label: '回答错误', icon: 'm9 9 6 6m0-6-6 6' },
  ];

  function selectRating(rating: Rating) {
    selectedRating.value = selectedRating.value === rating ? null : rating;
  }
</script>

<template>
  <div class="ai-agent-feedback" role="group" aria-label="回答评价">
    <button
      v-for="option in options"
      :key="option.value"
      type="button"
      class="feedback-button"
      :class="[`feedback-button--${option.value.toLowerCase()}`, { selected: selectedRating === option.value }]"
      :aria-pressed="selectedRating === option.value"
      @click="selectRating(option.value)"
    >
      <svg
        class="feedback-icon"
        width="16"
        height="16"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="1.8"
        stroke-linecap="round"
        stroke-linejoin="round"
        aria-hidden="true"
      >
        <circle cx="12" cy="12" r="9" />
        <path :d="option.icon" />
      </svg>
      <span>{{ option.label }}</span>
    </button>
  </div>
</template>

<style scoped>
  .ai-agent-feedback {
    display: grid;
    align-items: center;
    margin: 12px 0;
    padding: 8px 12px;
    min-width: 0;
    min-height: 48px;
    border-radius: 6px;
    background: #f5f6f7;
    box-sizing: border-box;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 12px;
  }
  .feedback-button {
    display: inline-flex;
    justify-content: center;
    align-items: center;
    padding: 5px 10px;
    min-width: 0;
    min-height: 32px;
    font-size: 14px;
    font-family: inherit;
    border: 1px solid #dee0e3;
    border-radius: 4px;
    white-space: nowrap;
    color: #646a73;
    background: #ffffff;
    gap: 6px;
    line-height: 20px;
    cursor: pointer;
    transition: border-color 0.15s, color 0.15s, background-color 0.15s;
  }
  .feedback-icon {
    flex-shrink: 0;
  }
  .feedback-button:hover {
    border-color: #8f959e;
    background: #f8f9fa;
  }
  .feedback-button--correct.selected {
    border-color: #34a853;
    color: #237b3a;
    background: #edf8ef;
  }
  .feedback-button--partial.selected {
    border-color: #d69c20;
    color: #996700;
    background: #fff8e6;
  }
  .feedback-button--incorrect.selected {
    border-color: #e05a5a;
    color: #c53535;
    background: #fff1f0;
  }
  .feedback-button:focus-visible {
    outline: 2px solid #3370ff;
    outline-offset: 2px;
  }
  @media (max-width: 480px) {
    .ai-agent-feedback {
      padding: 8px;
      gap: 8px;
    }
    .feedback-button {
      padding: 6px 4px;
      min-height: 36px;
      font-size: 13px;
    }
    .feedback-icon {
      display: none;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .feedback-button {
      transition: none;
    }
  }
</style>
