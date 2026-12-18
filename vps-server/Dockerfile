FROM node:20-alpine
WORKDIR /srv/watch-together
COPY package.json ./
RUN npm install --omit=dev
COPY . .
RUN mkdir -p /srv/watch-together/videos /srv/watch-together/data
EXPOSE 3000
CMD ["node", "server.js"]
