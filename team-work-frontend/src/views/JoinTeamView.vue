<script setup lang="ts">
import TeamEntry from '../components/TeamEntry.vue'
</script>

<template>
  <main class="page">
    <el-card class="card" shadow="never">
      <h1>进入团队</h1>
      <TeamEntry />
    </el-card>
  </main>
</template>

<style scoped>
.page { min-height: 100vh; display: grid; place-items: center; padding: 18px; background: #f4f5f7; }
.card { width: min(420px, 100%); min-width: 0; border-radius: 8px; }
h1 { margin: 0 0 4px; font-size: 20px; }
</style>
