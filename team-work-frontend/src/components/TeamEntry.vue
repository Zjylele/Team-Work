<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ApiError } from '../api/http'
import { useSessionStore } from '../stores/session'

const router = useRouter()
const session = useSessionStore()
const name = ref('')
const code = ref('')
const pending = ref<'create' | 'join' | 'logout'>()
const error = ref('')

async function enter(action: 'create' | 'join') {
  if (pending.value) return
  const teamName = name.value.trim()
  const invite = code.value.trim()
  if (action === 'create' && !teamName) {
    error.value = '请填写团队名称'
    return
  }
  if (action === 'join' && !/^[a-z0-9]{5}$/i.test(invite)) {
    error.value = '请输入 5 位字母或数字邀请码'
    return
  }
  error.value = ''
  pending.value = action
  try {
    if (action === 'create') await session.createTeam(teamName)
    else await session.joinTeam(invite.toUpperCase())
    ElMessage.success(action === 'create' ? '团队已创建' : '已加入团队')
    await router.replace('/')
  } catch (err) {
    error.value = err instanceof ApiError ? err.message : '无法进入团队，请重试'
  } finally {
    pending.value = undefined
  }
}

async function logout() {
  if (pending.value) return
  pending.value = 'logout'
  try {
    await session.logout()
  } finally {
    await router.replace('/login')
    pending.value = undefined
  }
}
</script>

<template>
  <div class="entry">
    <p class="hint">每个账号同时只能加入一个团队。退出当前团队后，可以重新选择。</p>
    <el-form @submit.prevent="enter('create')">
      <label for="team-name">团队名称</label>
      <el-input id="team-name" v-model="name" maxlength="64" placeholder="给新团队起个名字" />
      <el-button native-type="submit" type="primary" :disabled="!!pending" :loading="pending === 'create'">创建团队</el-button>
    </el-form>
    <el-divider>或</el-divider>
    <el-form @submit.prevent="enter('join')">
      <label for="team-invite">邀请码</label>
      <el-input id="team-invite" v-model="code" autocomplete="off" placeholder="队长提供的 5 位邀请码" />
      <el-button native-type="submit" :disabled="!!pending" :loading="pending === 'join'">加入团队</el-button>
    </el-form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="foot">
      <span>当前账号：{{ session.account?.displayName }}</span>
      <el-button link :disabled="!!pending" @click="logout">退出登录</el-button>
    </div>
  </div>
</template>

<style scoped>
.entry { min-width: 0; font-size: 14px; }
.hint { margin: 8px 0 20px; font-size: 13px; line-height: 1.65; }
label { display: block; margin-bottom: 6px; font-weight: 600; }
.el-form .el-button { width: 100%; margin-top: 12px; }
.foot { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 20px; font-size: 13px; }
.foot span, .error { overflow-wrap: anywhere; }
.error { background: #fff1f0; padding: 9px 12px; border-left: 3px solid #ba3527; }
</style>
