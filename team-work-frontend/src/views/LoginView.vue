<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ArrowRight, Lock, User } from '@element-plus/icons-vue'
import { useSessionStore } from '../stores/session'
import { ApiError } from '../api/http'

const router = useRouter()
const session = useSessionStore()
const loading = ref(false)
const errorMessage = ref('')
const form = reactive({ username: '', password: '' })
const columns = [
  {
    title: '待处理',
    tasks: [
      { title: '整理迭代需求', tag: '高优先级', owner: '李' },
      { title: '补充验收标准', tag: '设计规范', owner: '张' },
    ],
  },
  {
    title: '进行中',
    tasks: [
      { title: '完善项目看板', tag: '前端开发', owner: '王', progress: 68, due: '2 天后到期' },
      { title: '优化任务详情', tag: '交互优化', owner: '陈' },
    ],
  },
  {
    title: '已完成',
    tasks: [
      { title: '确定迭代目标', tag: '迭代计划', owner: '刘' },
      { title: '建立项目空间', tag: '项目配置', owner: '周' },
    ],
  },
]

async function submit() {
  if (loading.value) return
  errorMessage.value = ''
  if (!form.username.trim() || !form.password) {
    errorMessage.value = '请输入用户名和密码'
    return
  }

  loading.value = true
  try {
    await session.login(form.username, form.password)
    await router.push(session.team ? '/' : '/join')
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '登录失败，请重试'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <header class="brand"><span aria-hidden="true">T</span>Team-Work</header>
    <main class="login-layout">
      <section class="login-panel" aria-labelledby="login-title">
        <h1 id="login-title">欢迎回到 Team-Work</h1>
        <p class="intro">登录后查看项目进度，与团队一起推进任务。</p>
        <form class="login-form" @submit.prevent="submit">
          <div class="field">
            <label for="login-username">用户名</label>
            <el-input id="login-username" v-model="form.username" :prefix-icon="User"
              autocomplete="username" placeholder="请输入用户名" />
          </div>
          <div class="field">
            <label for="login-password">密码</label>
            <el-input id="login-password" v-model="form.password" :prefix-icon="Lock"
              autocomplete="current-password" placeholder="请输入密码" type="password" show-password />
          </div>
          <p v-if="errorMessage" class="error" role="alert">{{ errorMessage }}</p>
          <el-button class="submit" type="primary" native-type="submit" :loading="loading">
            <span class="submit-label">{{ loading ? '登录中' : '立即登录' }}</span>
            <el-icon v-if="!loading" class="arrow" aria-hidden="true"><ArrowRight /></el-icon>
          </el-button>
        </form>
        <p class="register">还没有账号？ <router-link to="/register">立即注册</router-link></p>
      </section>

      <aside class="showcase" aria-labelledby="showcase-title">
        <div>
          <h2 id="showcase-title">团队进度，一目了然</h2>
          <p>在项目看板中跟踪任务状态，了解下一步该做什么。</p>
        </div>
        <div class="board">
          <header>迭代任务看板 <span class="sprint">示例 · Sprint 14</span></header>
          <p class="board-metric">迭代目标达成率 <strong>92%</strong></p>
          <div class="columns">
            <section v-for="column in columns" :key="column.title" class="column">
              <h3><span aria-hidden="true"></span>{{ column.title }} <small>{{ column.tasks.length }}</small></h3>
              <article v-for="task in column.tasks" :key="task.title" class="task">
                <span class="task-tag">{{ task.tag }}</span>
                <strong>{{ task.title }}</strong>
                <small v-if="task.due">{{ task.due }}</small>
                <progress v-if="task.progress !== undefined" :value="task.progress" max="100"
                  :aria-label="task.title + '进度'" />
                <span class="owner" :aria-label="'负责人：' + task.owner">{{ task.owner }}</span>
              </article>
            </section>
          </div>
        </div>
      </aside>
    </main>
    <footer class="copyright">© Team-Work</footer>
  </div>
</template>

<style scoped>
.login-page {
  --accent: #4648bd;
  --brand: #6366f1;
  font-family: Manrope, "PingFang SC", "Microsoft YaHei", sans-serif;
  --muted: #56627a;
  box-sizing: border-box;
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  padding: 26px clamp(16px, 4vw, 60px);
  color: #16213c;
  background: radial-gradient(ellipse at top left, #eaf0ff, transparent 55%), #f6f8fc;
}
.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 17px;
  font-weight: 700;
}
.brand span {
  display: grid;
  width: 34px;
  height: 34px;
  place-items: center;
  border-radius: 10px;
  background: var(--accent);
  color: white;
}
.login-layout {
  display: grid;
  grid-template-columns: minmax(0, 45fr) minmax(0, 55fr);
  width: min(100%, 1160px);
  margin: auto;
  border: 1px solid #e2e8f5;
  border-radius: 24px;
  overflow: hidden;
  background: #fff;
  box-shadow: 0 28px 80px #26257916, 0 5px 18px #29285e0c;
}
.login-panel, .showcase { padding: clamp(24px, 4.3vw, 56px); }
h1, h2 { margin: 0; letter-spacing: -.025em; }
h1 { font-size: clamp(24px, 2.7vw, 33px); }
h2 { font-size: clamp(23px, 2.6vw, 32px); }
.intro, .showcase p, .register, .copyright {
  color: var(--muted);
  font-size: 14px;
  line-height: 1.6;
}
.intro, .showcase p { margin: 8px 0 0; }
.login-form { display: grid; gap: 18px; margin-top: 30px; }
.field { display: grid; gap: 8px; }
.field label { font-size: 14px; font-weight: 600; }
.field :deep(.el-input) {
  --el-input-height: 46px;
  --el-input-bg-color: #f6f8fc;
  --el-input-border-radius: 10px;
  --el-input-text-color: #16213c;
  --el-input-border-color: #dee5f2;
  --el-input-focus-border-color: var(--brand);
  --el-input-placeholder-color: #65718a;
  --el-input-icon-color: #65718a;
}
.login-form .el-button.submit {
  --el-button-bg-color: #5658dc;
  --el-button-border-color: #5658dc;
  --el-button-text-color: #fff;
  --el-button-hover-text-color: #fff;
  --el-button-active-text-color: #fff;
  --el-button-hover-bg-color: #4648d4;
  --el-button-hover-border-color: #4648d4;
  --el-button-active-bg-color: #3d3fbe;
  --el-button-active-border-color: #3d3fbe;
  color: #fff;
  background-image: linear-gradient(115deg, #5a5ddd, #494cc6);
  box-shadow: 0 5px 14px #5255d433;
  height: 46px;
  width: 100%;
  border-radius: 10px;
  font-weight: 600;
}
.login-form .submit:not(.is-disabled):hover,
.login-form .submit:not(.is-disabled):focus-visible {
  background-image: linear-gradient(115deg, #5053d2, #4144b9);
}
.login-form .submit:not(.is-disabled):active {
  background-image: linear-gradient(115deg, #474ac2, #373aa8);
}
.login-form .submit .submit-label { color: #ffffff !important; }
.arrow { margin-inline-start: 8px; }
.arrow :deep(path) { fill: #ffffff; }
.error { margin: 0; color: #b42318; font-size: 14px; }
.register { margin: 26px 0 0; text-align: center; }
.register a { color: var(--accent); font-weight: 600; }
.register a:hover { text-decoration: underline; }
.showcase {
  display: flex;
  min-width: 0;
  flex-direction: column;
  justify-content: center;
  gap: 28px;
  background: radial-gradient(ellipse at top right, #d9d9ff, transparent 68%),
    radial-gradient(ellipse at bottom left, #deebff, transparent 72%),
    linear-gradient(145deg, #f1f5ff, #e7edfb);
}
.board {
  padding: 16px;
  border-radius: 16px;
  background: #fff;
  box-shadow: 0 18px 42px #302b8522, 0 3px 10px #302b850d;
}
.board header { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-weight: 700; }
.board header span { font-size: 12px; color: var(--muted); font-weight: 500; }
.columns { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin-top: 14px; }
.column { padding: 8px; border-radius: 10px; background: #f2f5fc; }
.column h3 { display: flex; align-items: center; gap: 5px; margin: 0 0 8px; font-size: 12px; }
.column h3 span { width: 7px; height: 7px; flex: none; border-radius: 50%; background: #7c8ba6; }
.column:nth-child(2) h3 span { background: #4262df; }
.column:nth-child(3) h3 span { background: #1f9566; }
.task {
  margin-top: 6px;
  padding: 8px 6px;
  border: 1px solid #e4eaf6;
  border-radius: 6px;
  background: #fff;
  font-size: 12px;
  overflow-wrap: anywhere;
}
.board .board-metric { margin: 5px 0 0; font-size: 12px; }
.board-metric strong { color: #216649; }
.task small { color: #56627a; font-size: 11px; }
.sprint, .task-tag, .owner, .column small { background: #e8ecfa; border-radius: 6px; }
.sprint, .task-tag { padding: 3px 6px; }
.column small { margin-inline-start: auto; padding: 1px 5px; font-size: 11px; }
.task { display: grid; justify-items: start; gap: 7px; padding: 9px; }
.task-tag { color: #30388c; font-size: 10px; }
.column:first-child .task:first-of-type .task-tag { background: #fde6e5; color: #942c2c; }
.column:last-child .task-tag { background: #e1f3ea; color: #216649; }
.owner {
  display: grid;
  justify-self: end;
  place-items: center;
  width: 21px;
  height: 21px;
  border-radius: 50%;
  color: #30388c;
  font-size: 11px;
}
.task progress { width: 100%; height: 6px; accent-color: #5658dc; }
.copyright { margin-top: 24px; text-align: center; }
.brand { margin-bottom: 24px; }
@media (max-width: 800px) {
  .login-layout { display: block; max-width: 480px; }
  .showcase { display: none; }
}
</style>
