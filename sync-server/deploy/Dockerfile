FROM node:22-alpine
WORKDIR /app
COPY package.json ./
RUN npm install --omit=dev --no-audit --no-fund
COPY src ./src
COPY web ./web
ENV HOST=0.0.0.0
ENV PORT=8780
ENV DATA_DIR=/data
ENV PUBLIC_URL=http://100.93.75.119:8780
VOLUME ["/data"]
EXPOSE 8780
CMD ["node", "src/index.mjs"]
